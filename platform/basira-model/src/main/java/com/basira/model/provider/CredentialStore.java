package com.basira.model.provider;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 按引用读取模型提供方凭据（API Key），两个来源：
 * <ol>
 *   <li>管理台录入的凭据（{@code me_credential}）：AES-256-GCM 加密保存，密钥来自 {@code MODEL_CREDENTIAL_KEY}；
 *       只能写入、替换、删除，不能读出（界面上只显示指纹）；</li>
 *   <li>密钥管理系统（Kubernetes Secret）挂载的目录，文件名即引用。</li>
 * </ol>
 * 同名时以管理台录入的为准。解密结果在实例内缓存 {@code cache}，换 Key 后最迟这么久生效，无需重启。
 * 凭据不写日志、不出现在接口返回和审计中。
 */
public class CredentialStore {

    private static final Pattern REF = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,127}");
    private static final int IV = 12;

    private final Path dir;
    private final JdbcTemplate jdbc;
    private final SecretKey key;
    private final Duration cache;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Cached> cached = new ConcurrentHashMap<>();

    private record Cached(Optional<String> value, Instant at) {
    }

    /** 只读挂载目录（测试、没有数据库时）。 */
    public CredentialStore(String dir) {
        this(dir, null, null, Duration.ZERO, Clock.systemUTC());
    }

    public CredentialStore(String dir, JdbcTemplate jdbc, String base64Key, Duration cache, Clock clock) {
        this.dir = dir == null || dir.isBlank() ? null : Path.of(dir);
        this.jdbc = jdbc;
        this.key = parseKey(base64Key);
        this.cache = cache == null ? Duration.ZERO : cache;
        this.clock = clock;
    }

    public static boolean validRef(String ref) {
        return ref != null && REF.matcher(ref).matches() && !ref.contains("..");
    }

    /** 是否配置了加密密钥（没有配置时不能在管理台录入凭据）。 */
    public boolean writable() {
        return jdbc != null && key != null;
    }

    public Optional<String> read(String ref) {
        if (ref == null) {
            return Optional.empty();
        }
        if (!validRef(ref)) {
            throw new IllegalArgumentException("Invalid credential reference");
        }
        Instant now = clock.instant();
        Cached c = cached.get(ref);
        if (c != null && c.at().plus(cache).isAfter(now)) {
            return c.value();
        }
        Optional<String> v = fromDatabase(ref);
        if (v.isEmpty()) {
            v = fromFile(ref);
        }
        cached.put(ref, new Cached(v, now));
        return v;
    }

    private Optional<String> fromDatabase(String ref) {
        if (jdbc == null) {
            return Optional.empty();
        }
        List<byte[]> rows = jdbc.query("SELECT ciphertext FROM me_credential WHERE name = ?", (rs, i) -> rs.getBytes(1), ref);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        if (key == null) {
            throw new IllegalStateException("Credential key is not configured");
        }
        return Optional.of(decrypt(rows.get(0)));
    }

    private Optional<String> fromFile(String ref) {
        if (dir == null) {
            return Optional.empty();
        }
        Path f = dir.resolve(ref);
        if (!Files.isRegularFile(f)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(f, StandardCharsets.UTF_8).strip());
        } catch (IOException e) {
            throw new IllegalStateException("Credential " + ref + " is not available");
        }
    }

    // ---------- 管理台 ----------

    /** 凭据列表：名称、指纹、来源、修改时间、被哪些提供方引用。不含凭据本身。 */
    public List<Map<String, Object>> list() {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        if (jdbc != null) {
            jdbc.query("SELECT name, fingerprint, updated_at, updated_by FROM me_credential ORDER BY name", rs -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("name", rs.getString(1));
                m.put("source", "CONSOLE");
                m.put("fingerprint", rs.getString(2));
                m.put("updated_at", rs.getTimestamp(3).toInstant().toString());
                m.put("updated_by", rs.getString(4));
                out.put(rs.getString(1), m);
            });
        }
        if (dir != null && Files.isDirectory(dir)) {
            try (var files = Files.list(dir)) {
                files.filter(Files::isRegularFile).map(f -> f.getFileName().toString()).filter(CredentialStore::validRef)
                        .sorted().forEach(n -> out.computeIfAbsent(n, k -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("name", k);
                            m.put("source", "MOUNTED");
                            return m;
                        }));
            } catch (IOException e) {
                // 挂载目录不可读时只列出管理台录入的凭据
            }
        }
        if (jdbc != null) {
            jdbc.query("SELECT credential_ref, id, name FROM me_provider WHERE credential_ref IS NOT NULL ORDER BY id", rs -> {
                Map<String, Object> m = out.get(rs.getString(1));
                if (m != null) {
                    @SuppressWarnings("unchecked")
                    List<String> used = (List<String>) m.computeIfAbsent("used_by", k -> new java.util.ArrayList<String>());
                    used.add(rs.getString(3));
                }
            });
        }
        out.values().forEach(m -> m.putIfAbsent("used_by", List.of()));
        return List.copyOf(out.values());
    }

    /** 写入或替换（轮换）。@return 新凭据的指纹 */
    public String put(String name, String secret, String actor) {
        if (!writable()) {
            throw new IllegalStateException("Credential key is not configured");
        }
        String fp = fingerprint(secret);
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO me_credential (name, ciphertext, fingerprint, created_at, created_by, updated_at, updated_by)
                VALUES (?, ?, ?, ?, ?, ?, ?) ON CONFLICT (name) DO UPDATE SET ciphertext = excluded.ciphertext,
                  fingerprint = excluded.fingerprint, updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                name, encrypt(secret), fp, java.sql.Timestamp.from(now), actor, java.sql.Timestamp.from(now), actor);
        cached.remove(name);
        return fp;
    }

    public boolean delete(String name) {
        cached.remove(name);
        return jdbc.update("DELETE FROM me_credential WHERE name = ?", name) > 0;
    }

    public boolean exists(String name) {
        if (jdbc != null && !jdbc.queryForList("SELECT 1 FROM me_credential WHERE name = ?", name).isEmpty()) {
            return true;
        }
        return dir != null && Files.isRegularFile(dir.resolve(name));
    }

    static String fingerprint(String secret) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-256").digest(secret.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(h, 0, 8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private byte[] encrypt(String secret) {
        try {
            byte[] iv = new byte[IV];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(secret.getBytes(StandardCharsets.UTF_8));
            byte[] out = new byte[IV + ct.length];
            System.arraycopy(iv, 0, out, 0, IV);
            System.arraycopy(ct, 0, out, IV, ct.length);
            return out;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot encrypt credential", e);
        }
    }

    private String decrypt(byte[] blob) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, blob, 0, IV));
            return new String(c.doFinal(blob, IV, blob.length - IV), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot decrypt credential");
        }
    }

    private static SecretKey parseKey(String base64) {
        if (base64 == null || base64.isBlank()) {
            return null;
        }
        byte[] k = Base64.getDecoder().decode(base64.strip());
        if (k.length != 32) {
            throw new IllegalStateException("MODEL_CREDENTIAL_KEY must be 32 bytes (Base64)");
        }
        return new SecretKeySpec(k, "AES");
    }
}
