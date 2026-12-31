package com.basira.iam.client;

import com.basira.iam.domain.IamErrors;
import com.basira.sdk.core.crypto.PasswordHasher;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.event.EventPublisher;
import java.security.SecureRandom;
import java.sql.Array;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 服务凭据（{@code iam_service_client}）：服务用它换取服务令牌。
 * 系统管理员创建、轮换密钥、停用和启用；安全管理员设置权限点（与账号的“建号 / 授权”分离一致）。
 * 密钥只在创建、轮换时返回一次，库中只存 bcrypt 哈希。权限点变化在服务下次换取令牌时生效（最长为服务令牌有效期）。
 */
@Service
public class ServiceClientService {

    public static final int MIN_GRACE_HOURS = 0;
    public static final int MAX_GRACE_HOURS = 168;
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Secret(String clientId, String clientSecret, Instant previousValidUntil) {
    }

    public record Verified(String clientId, List<String> permissions) {
    }

    private final JdbcTemplate jdbc;
    private final PasswordHasher hasher;
    private final EventPublisher events;
    private final Clock clock;

    public ServiceClientService(JdbcTemplate jdbc, PasswordHasher hasher, EventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.hasher = hasher;
        this.events = events;
        this.clock = clock;
    }

    public List<Map<String, Object>> list() {
        return jdbc.queryForList("""
                SELECT id, description, permissions, status, created_at, updated_at, secret_rotated_at,
                       prev_valid_until, last_token_at, version
                FROM iam_service_client ORDER BY id""").stream().map(ServiceClientService::toJson).toList();
    }

    public Map<String, Object> get(String id) {
        return jdbc.queryForList("""
                SELECT id, description, permissions, status, created_at, updated_at, secret_rotated_at,
                       prev_valid_until, last_token_at, version
                FROM iam_service_client WHERE id = ?""", id).stream().findFirst().map(ServiceClientService::toJson)
                .orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
    }

    @Transactional
    public Secret create(String id, String description) {
        String cid = id == null ? "" : id.trim();
        if (!cid.matches("[a-z][a-z0-9-]{2,47}")) {
            throw new BasiraException(SdkErrors.VALIDATION, Msg.of("iam.client.bad_id"));
        }
        String secret = newSecret();
        try {
            jdbc.update("""
                    INSERT INTO iam_service_client (id, secret_hash, permissions, status, description, secret_rotated_at)
                    VALUES (?, ?, '{}', 'ACTIVE', ?, ?)""", cid, hasher.hash(secret), trim(description),
                    Timestamp.from(clock.instant()));
        } catch (DuplicateKeyException e) {
            throw new BasiraException(IamErrors.DUPLICATE_CLIENT);
        }
        events.publish("iam.events", cid, "iam.service-client.created", Map.of("client_id", cid));
        return new Secret(cid, secret, null);
    }

    /** 生成新密钥；旧密钥在 {@code graceHours} 小时内仍然有效（0 表示立即失效）。 */
    @Transactional
    public Secret rotate(String id, int graceHours) {
        if (graceHours < MIN_GRACE_HOURS || graceHours > MAX_GRACE_HOURS) {
            throw new BasiraException(SdkErrors.VALIDATION,
                    Msg.of("iam.client.bad_grace", MIN_GRACE_HOURS, MAX_GRACE_HOURS));
        }
        lock(id);
        String secret = newSecret();
        Instant now = clock.instant();
        Instant until = graceHours == 0 ? null : now.plus(Duration.ofHours(graceHours));
        jdbc.update("""
                UPDATE iam_service_client SET prev_secret_hash = CASE WHEN ?::timestamptz IS NULL THEN NULL ELSE secret_hash END,
                  prev_valid_until = ?, secret_hash = ?, secret_rotated_at = ?, updated_at = ?, version = version + 1
                WHERE id = ?""", ts(until), ts(until), hasher.hash(secret), Timestamp.from(now), Timestamp.from(now), id);
        events.publish("iam.events", id, "iam.service-client.rotated", Map.of("client_id", id));
        return new Secret(id, secret, until);
    }

    @Transactional
    public Map<String, Object> setStatus(String id, boolean active) {
        Map<String, Object> c = lock(id);
        String target = active ? "ACTIVE" : "DISABLED";
        if (target.equals(c.get("status"))) {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
        jdbc.update("UPDATE iam_service_client SET status = ?, updated_at = now(), version = version + 1 WHERE id = ?",
                target, id);
        events.publish("iam.events", id, active ? "iam.service-client.enabled" : "iam.service-client.disabled",
                Map.of("client_id", id));
        return get(id);
    }

    /** 设置服务身份的权限点（完整列表）。只能选已注册、未废弃的权限点。 */
    @Transactional
    public Map<String, Object> setPermissions(String id, int expectedVersion, List<String> permissions) {
        Map<String, Object> c = lock(id);
        if (((Number) c.get("version")).intValue() != expectedVersion) {
            throw new BasiraException(SdkErrors.VERSION_CONFLICT);
        }
        TreeSet<String> wanted = new TreeSet<>(permissions == null ? List.of() : permissions);
        if (!wanted.isEmpty()) {
            List<String> known = jdbc.queryForList(
                    "SELECT code FROM iam_permission WHERE code = ANY (?) AND NOT deprecated", String.class,
                    (Object) wanted.toArray(String[]::new));
            if (known.size() != wanted.size()) {
                TreeSet<String> bad = new TreeSet<>(wanted);
                known.forEach(bad::remove);
                throw new BasiraException(IamErrors.BAD_PERMISSION, Msg.of("iam.client.unknown_permissions",
                        String.join(", ", bad)));
            }
        }
        jdbc.update("""
                UPDATE iam_service_client SET permissions = ?, updated_at = now(), version = version + 1 WHERE id = ?""",
                (Object) wanted.toArray(String[]::new), id);
        events.publish("iam.events", id, "iam.service-client.permissions-changed",
                Map.of("client_id", id, "permissions", List.copyOf(wanted)));
        return get(id);
    }

    /** 换取服务令牌时校验凭据：当前密钥，或宽限期内的旧密钥。 */
    @Transactional
    public Optional<Verified> verify(String clientId, String clientSecret) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT secret_hash, prev_secret_hash, prev_valid_until, permissions FROM iam_service_client
                WHERE id = ? AND status = 'ACTIVE'""", clientId);
        String given = clientSecret == null ? "" : clientSecret;
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> r = rows.get(0);
        boolean ok = hasher.matches(given, (String) r.get("secret_hash"));
        if (!ok && r.get("prev_secret_hash") != null && r.get("prev_valid_until") != null
                && ((Timestamp) r.get("prev_valid_until")).toInstant().isAfter(clock.instant())) {
            ok = hasher.matches(given, (String) r.get("prev_secret_hash"));
        }
        if (!ok) {
            return Optional.empty();
        }
        jdbc.update("UPDATE iam_service_client SET last_token_at = ? WHERE id = ?", Timestamp.from(clock.instant()),
                clientId);
        return Optional.of(new Verified(clientId, strings(r.get("permissions"))));
    }

    private Map<String, Object> lock(String id) {
        return jdbc.queryForList("SELECT status, version FROM iam_service_client WHERE id = ? FOR UPDATE", id).stream()
                .findFirst().orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
    }

    private static Map<String, Object> toJson(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        m.put("permissions", strings(row.get("permissions")));
        return m;
    }

    static List<String> strings(Object array) {
        if (array == null) {
            return List.of();
        }
        try {
            return new ArrayList<>(Arrays.asList((String[]) ((Array) array).getArray()));
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static String trim(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        String t = s.trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static String newSecret() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }
}
