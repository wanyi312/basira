package com.basira.model.voiceprint;

import com.basira.model.data.DataClient;
import com.basira.model.domain.ModelErrors;
import com.basira.model.provider.ModelCallException;
import com.basira.model.provider.ModelClient;
import com.basira.model.provider.Provider;
import com.basira.model.provider.ProviderRepository;
import com.basira.model.quota.QuotaService;
import com.basira.model.routing.RouteRequest;
import com.basira.model.routing.Router;
import com.basira.model.support.OrgScope;
import com.basira.model.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 声纹库（设计第 6 章）。声纹引擎只负责“语音 → 声纹向量”（{@link ModelClient#voiceprints}），登记、比对、解除都在这里。
 * <ul>
 *   <li>向量用 AES-256-GCM 加密保存，密钥来自 {@code MODEL_VOICEPRINT_KEY}（Base64，32 字节）；没有配置密钥时不能登记，
 *       流水线的声纹步骤只提取不比对。</li>
 *   <li>按组织隔离；公共素材的说话人只在提出处理的组织内比对，不建立公共声纹库（第一期公共素材的作业不比对）。</li>
 *   <li>只比较同一引擎（模型名@版本）的向量；换引擎后由系统管理员发起重新提取（样本出处：素材 + 时间范围）。</li>
 *   <li>相似度只是候选，界面显示为“声音相似，待确认”。</li>
 * </ul>
 */
public class VoiceprintService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(VoiceprintService.class);
    public static final String CAPABILITY = "voiceprint.extract";
    private static final long MAX_AUDIO_BYTES = 200L * 1024 * 1024;
    private static final int MAX_PER_ENTITY = 5;

    public record Settings(String keyBase64, double threshold, int topK, long minEnrollMs, long minSearchMs) {
    }

    private final JdbcTemplate jdbc;
    private final DataClient data;
    private final ModelClient models;
    private final Router router;
    private final ProviderRepository providers;
    private final QuotaService quotas;
    private final OrgScope orgScope;
    private final Clock clock;
    private final Settings settings;
    private final SecretKeySpec key;
    private final SecureRandom random = new SecureRandom();

    public VoiceprintService(JdbcTemplate jdbc, DataClient data, ModelClient models, Router router, ProviderRepository providers,
                             QuotaService quotas, OrgScope orgScope, Clock clock, Settings settings) {
        this.jdbc = jdbc;
        this.data = data;
        this.models = models;
        this.router = router;
        this.providers = providers;
        this.quotas = quotas;
        this.orgScope = orgScope;
        this.clock = clock;
        this.settings = settings;
        SecretKeySpec k = null;
        if (settings.keyBase64() != null && !settings.keyBase64().isBlank()) {
            byte[] raw = Base64.getDecoder().decode(settings.keyBase64().strip());
            if (raw.length != 32) {
                throw new IllegalStateException("model.voiceprint.key must be 32 bytes (Base64)");
            }
            k = new SecretKeySpec(raw, "AES");
        }
        this.key = k;
    }

    public boolean enabled() {
        return key != null;
    }

    public Settings settings() {
        return settings;
    }

    public static String engine(Provider p) {
        String v = p.modelName() + "@" + (p.modelVersion() == null ? "" : p.modelVersion());
        return v.length() > 128 ? v.substring(0, 128) : v;
    }

    // ---------------------------------------------------------------- 比对

    /** 在本组织声纹库中查找与 vector 相似的已登记说话人（同一引擎），最多 topK 个，相似度不低于阈值。 */
    public List<Map<String, Object>> search(String orgId, String engine, float[] vector) {
        if (key == null || "PUBLIC".equals(orgId)) {
            return List.of();
        }
        List<Map<String, Object>> hits = new ArrayList<>();
        orgScope.run(orgId, () -> jdbc.query("""
                SELECT id, entity_id, label, vector FROM me_voiceprint
                WHERE org_id = ? AND engine = ? AND status = 'ACTIVE' AND dims = ?""", rs -> {
            double score = cosine(vector, decrypt(rs.getBytes("vector")));
            if (score >= settings.threshold()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("voiceprint_id", rs.getString("id"));
                m.put("entity_id", rs.getString("entity_id"));
                m.put("label", rs.getString("label"));
                m.put("score", Math.round(Math.min(1, score) * 10000) / 10000.0);
                hits.add(m);
            }
        }, orgId, engine, vector.length));
        hits.sort(Comparator.comparingDouble((Map<String, Object> m) -> -((Number) m.get("score")).doubleValue()));
        // 同一实体的多个样本只保留最高的一个
        List<Map<String, Object>> out = new ArrayList<>();
        Set<Object> seen = new java.util.HashSet<>();
        for (Map<String, Object> h : hits) {
            if (seen.add(h.get("entity_id")) && out.size() < settings.topK()) {
                out.add(h);
            }
        }
        return out;
    }

    static double cosine(float[] a, float[] b) {
        if (a.length != b.length) {
            return 0;
        }
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return na == 0 || nb == 0 ? 0 : dot / Math.sqrt(na * nb);
    }

    // ---------------------------------------------------------------- 登记、解除

    /**
     * 登记：{@code {"asset_id", "speaker_label" | "segments": [{"start_ms", "end_ms"}], "entity_id", "label"?}}。
     * 用素材原文件和时间范围重新提取声纹（不使用作业中的中间结果），样本出处一并保存，换引擎时据此重新提取。
     */
    public Map<String, Object> enroll(BasiraContext ctx, Map<String, Object> in) {
        if (key == null) {
            throw new BasiraException(ModelErrors.STATE, com.basira.sdk.core.error.Msg.of("me.voiceprint.disabled"));
        }
        String org = ctx.orgId();
        String assetId = str(in, "asset_id");
        String entityId = str(in, "entity_id");
        if (assetId == null || entityId == null) {
            throw bad("asset_id/entity_id");
        }
        Map<String, Object> asset = asset(org, assetId);
        if (!(asset.get("mime_type") instanceof String mime) || !mime.startsWith("audio/")) {
            throw bad("asset_id");
        }
        Map<String, Object> entity;
        try {
            entity = data.entity(org, entityId);
        } catch (DataClient.NotFound e) {
            throw bad("entity_id");
        }
        if ("merged".equals(entity.get("state"))) {
            throw bad("entity_id");
        }
        String speaker = str(in, "speaker_label");
        List<ModelClient.Turn> turns = turns(org, assetId, speaker, in.get("segments"));
        long total = turns.stream().mapToLong(t -> t.endMs() - t.startMs()).sum();
        if (total < settings.minEnrollMs()) {
            throw new BasiraException(ModelErrors.BAD_REQUEST,
                    com.basira.sdk.core.error.Msg.of("me.voiceprint.too_short", settings.minEnrollMs() / 1000));
        }
        String label = str(in, "label") != null ? str(in, "label") : String.valueOf(entity.getOrDefault("label", entityId));
        if (label.length() > 200) {
            throw bad("label");
        }
        Integer count = orgScope.call(org, () -> jdbc.queryForObject(
                "SELECT count(*) FROM me_voiceprint WHERE org_id = ? AND entity_id = ? AND status = 'ACTIVE'", Integer.class, org, entityId));
        if (count != null && count >= MAX_PER_ENTITY) {
            throw new BasiraException(ModelErrors.STATE, com.basira.sdk.core.error.Msg.of("me.voiceprint.too_many", MAX_PER_ENTITY));
        }
        String classification = asset.get("classification") instanceof String c ? c : null;
        Extracted x = extract(org, assetId, classification, String.valueOf(asset.get("mime_type")), turns, ctx.actorId());
        String id = Ids.next("VP");
        Instant now = clock.instant();
        Map<String, Object> sample = new LinkedHashMap<>();
        sample.put("asset_id", assetId);
        sample.put("speaker_label", speaker);
        sample.put("segments", turns.stream().map(t -> Map.of("start_ms", t.startMs(), "end_ms", t.endMs())).toList());
        orgScope.run(org, () -> jdbc.update("""
                INSERT INTO me_voiceprint (id, org_id, entity_id, label, engine, provider_id, dims, vector, sample, duration_ms,
                  status, enrolled_by, enrolled_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?)""", id, org, entityId, label, x.engine(), x.providerId(),
                x.vector().length, encrypt(x.vector()), Sql.jsonb(sample), total, ctx.actorId(), Sql.ts(now)));
        return get(ctx, id);
    }

    private record Extracted(float[] vector, String engine, String providerId) {
    }

    private Extracted extract(String org, String assetId, String classification, String mime, List<ModelClient.Turn> turns, String jobRef) {
        List<Provider> candidates = router.candidates(new RouteRequest(CAPABILITY, org, classification, assetId, Set.of()));
        if (candidates.isEmpty()) {
            throw new BasiraException(ModelErrors.NO_PROVIDER);
        }
        // 同一引擎的向量才能比对：只用首选提供方；页面调用，满了等几秒
        Provider p = candidates.get(0);
        com.basira.model.provider.CapacityGate.Pick pick = gate == null ? null : gate.pick(List.of(p), new java.util.HashSet<>(), org,
                CAPABILITY, com.basira.model.provider.Usage.INTERACTIVE, quotas.limits(org, CAPABILITY).maxConcurrency(), null,
                x -> Duration.ofMillis(x.timeoutBaseMs()).plusSeconds(30), System.nanoTime() + INTERACTIVE_WAIT.toNanos());
        try {
            return extractWith(p, org, assetId, mime, turns);
        } finally {
            if (pick != null) {
                gate.release(pick.token());
            }
        }
    }

    private static final Duration INTERACTIVE_WAIT = Duration.ofSeconds(3);
    private com.basira.model.provider.CapacityGate gate;

    public void setCapacity(com.basira.model.provider.CapacityGate gate) {
        this.gate = gate;
    }

    private Extracted extractWith(Provider p, String org, String assetId, String mime, List<ModelClient.Turn> turns) {
        byte[] audio = data.content(org, assetId, MAX_AUDIO_BYTES);
        List<ModelClient.Turn> single = turns.stream().map(t -> new ModelClient.Turn("ENROLL", t.startMs(), t.endMs())).toList();
        long started = System.nanoTime();
        try {
            List<ModelClient.Voiceprint> vps = models.voiceprints(p, audio, assetId + ext(mime), single,
                    Duration.ofMillis(p.timeoutBaseMs()));
            if (vps.isEmpty()) {
                throw ModelCallException.provider("BAD_RESPONSE", "no voiceprint returned");
            }
            long secs = single.stream().mapToLong(t -> t.endMs() - t.startMs()).sum() / 1000;
            quotas.record(org, CAPABILITY, p.id(), p.network(), null, secs, (System.nanoTime() - started) / 1_000_000, "OK");
            return new Extracted(vps.get(0).vector(), engine(p), p.id());
        } catch (ModelCallException e) {
            quotas.record(org, CAPABILITY, p.id(), p.network(), null, 0, (System.nanoTime() - started) / 1_000_000, "ERROR");
            throw new BasiraException(ModelErrors.DEPENDENCY, Map.of("provider", p.id()));
        }
    }

    private List<ModelClient.Turn> turns(String org, String assetId, String speaker, Object segments) {
        List<ModelClient.Turn> out = new ArrayList<>();
        if (segments instanceof List<?> l && !l.isEmpty()) {
            for (Object o : l) {
                if (!(o instanceof Map<?, ?> m) || !(m.get("start_ms") instanceof Number s) || !(m.get("end_ms") instanceof Number e)
                        || s.longValue() < 0 || e.longValue() <= s.longValue()) {
                    throw bad("segments");
                }
                out.add(new ModelClient.Turn("ENROLL", s.longValue(), e.longValue()));
            }
        } else if (speaker != null) {
            for (Map<String, Object> s : data.segments(org, assetId)) {
                if (speaker.equals(s.get("speaker_label")) && s.get("start_ms") instanceof Number a && s.get("end_ms") instanceof Number b
                        && b.longValue() > a.longValue()) {
                    out.add(new ModelClient.Turn("ENROLL", a.longValue(), b.longValue()));
                }
            }
            if (out.isEmpty()) {
                throw bad("speaker_label");
            }
        } else {
            throw bad("speaker_label/segments");
        }
        if (out.size() > 200) {
            throw bad("segments");
        }
        return out;
    }

    public Map<String, Object> revoke(BasiraContext ctx, String id, Map<String, Object> in) {
        String reason = str(in, "reason");
        if (reason == null || reason.length() > 500) {
            throw bad("reason");
        }
        int n = orgScope.call(ctx.orgId(), () -> jdbc.update("""
                UPDATE me_voiceprint SET status = 'REVOKED', revoked_by = ?, revoked_at = ?, revoke_reason = ?, version = version + 1
                WHERE id = ? AND org_id = ? AND status = 'ACTIVE'""", ctx.actorId(), Sql.ts(clock.instant()), reason, id, ctx.orgId()));
        if (n == 0) {
            get(ctx, id); // 不存在时 404
            throw new BasiraException(ModelErrors.STATE);
        }
        return get(ctx, id);
    }

    public Map<String, Object> get(BasiraContext ctx, String id) {
        return orgScope.call(ctx.orgId(), () -> jdbc.query("SELECT * FROM me_voiceprint WHERE id = ? AND org_id = ?",
                rs -> {
                    if (!rs.next()) {
                        throw new BasiraException(ModelErrors.CONFIG_NOT_FOUND);
                    }
                    return row(rs);
                }, id, ctx.orgId()));
    }

    public List<Map<String, Object>> list(BasiraContext ctx, String entityId, boolean includeRevoked) {
        StringBuilder sql = new StringBuilder("SELECT * FROM me_voiceprint WHERE org_id = ?");
        List<Object> args = new ArrayList<>(List.of(ctx.orgId()));
        if (entityId != null && !entityId.isBlank()) {
            sql.append(" AND entity_id = ?");
            args.add(entityId);
        }
        if (!includeRevoked) {
            sql.append(" AND status = 'ACTIVE'");
        }
        sql.append(" ORDER BY enrolled_at DESC LIMIT 500");
        return orgScope.call(ctx.orgId(), () -> jdbc.query(sql.toString(), (rs, i) -> row(rs), args.toArray()));
    }

    // ---------------------------------------------------------------- 换引擎

    /**
     * 换引擎后重新提取：当前首选的声纹提供方（优先级最高、启用中）为准，把其他引擎的声纹用样本重新提取。
     * 每次最多处理 limit 条；返回处理数、失败数和剩余数。
     */
    public Map<String, Object> reextract(int limit) {
        Provider current = providers.forCapability(CAPABILITY).stream().filter(p -> "ACTIVE".equals(p.status()))
                .min(Comparator.comparingInt(Provider::priority)).orElseThrow(() -> new BasiraException(ModelErrors.NO_PROVIDER));
        String engine = engine(current);
        List<Map<String, Object>> orgs = jdbc.queryForList("SELECT org_id, stale FROM me_voiceprint_stale_orgs(?)", engine);
        int done = 0, failed = 0;
        long remaining = 0;
        for (Map<String, Object> o : orgs) {
            String org = (String) o.get("org_id");
            remaining += ((Number) o.get("stale")).longValue();
            if (done + failed >= limit) {
                continue;
            }
            int max = limit - done - failed;
            List<Map<String, Object>> rows = orgScope.call(org, () -> jdbc.queryForList("""
                    SELECT id, sample::text AS sample FROM me_voiceprint WHERE org_id = ? AND status = 'ACTIVE' AND engine <> ?
                    ORDER BY enrolled_at LIMIT ?""", org, engine, max));
            com.fasterxml.jackson.databind.ObjectMapper om = new com.fasterxml.jackson.databind.ObjectMapper();
            for (Map<String, Object> r : rows) {
                Map<String, Object> sample;
                try {
                    sample = om.readValue((String) r.get("sample"), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
                } catch (Exception e) {
                    failed++;
                    continue;
                }
                String assetId = (String) sample.get("asset_id");
                try {
                    List<ModelClient.Turn> turns = turns(org, assetId, null, sample.get("segments"));
                    Map<String, Object> asset = asset(org, assetId);
                    String classification = asset.get("classification") instanceof String c ? c : null;
                    Extracted x = orgScope.call(org,
                            () -> extract(org, assetId, classification, String.valueOf(asset.get("mime_type")), turns, null));
                    if (!x.engine().equals(engine)) {
                        log.warn("Voiceprint {} cannot use the current engine {}", r.get("id"), engine);
                        failed++; // 当前不能用首选引擎（如密级限制）
                        continue;
                    }
                    orgScope.run(org, () -> jdbc.update("""
                            UPDATE me_voiceprint SET engine = ?, provider_id = ?, dims = ?, vector = ?, reextracted_at = ?, version = version + 1
                            WHERE id = ?""", x.engine(), x.providerId(), x.vector().length, encrypt(x.vector()), Sql.ts(clock.instant()),
                            r.get("id")));
                    done++;
                    remaining--;
                } catch (RuntimeException e) {
                    log.warn("Voiceprint {} re-extraction failed: {}", r.get("id"), e.toString());
                    failed++;
                }
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("engine", engine);
        out.put("reextracted", done);
        out.put("failed", failed);
        out.put("remaining", remaining);
        return out;
    }

    // ---------------------------------------------------------------- 加密

    byte[] encrypt(float[] v) {
        try {
            ByteBuffer plain = ByteBuffer.allocate(v.length * 4);
            for (float f : v) {
                plain.putFloat(f);
            }
            byte[] iv = new byte[12];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, iv));
            byte[] ct = c.doFinal(plain.array());
            return ByteBuffer.allocate(iv.length + ct.length).put(iv).put(ct).array();
        } catch (Exception e) {
            throw new IllegalStateException("Cannot encrypt voiceprint", e);
        }
    }

    float[] decrypt(byte[] data) {
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, data, 0, 12));
            ByteBuffer b = ByteBuffer.wrap(c.doFinal(data, 12, data.length - 12));
            float[] v = new float[b.remaining() / 4];
            for (int i = 0; i < v.length; i++) {
                v[i] = b.getFloat();
            }
            return v;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot decrypt voiceprint", e);
        }
    }

    // ---------------------------------------------------------------- 公共

    private Map<String, Object> asset(String org, String assetId) {
        try {
            return data.asset(org, assetId);
        } catch (DataClient.NotFound e) {
            throw new BasiraException(ModelErrors.ASSET_NOT_FOUND);
        }
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("entity_id", rs.getString("entity_id"));
        m.put("label", rs.getString("label"));
        m.put("engine", rs.getString("engine"));
        m.put("dims", rs.getInt("dims"));
        m.put("sample", Sql.map(rs, "sample"));
        m.put("duration_ms", rs.getLong("duration_ms"));
        m.put("status", rs.getString("status"));
        m.put("enrolled_by", rs.getString("enrolled_by"));
        m.put("enrolled_at", rs.getTimestamp("enrolled_at").toInstant().toString());
        m.put("reextracted_at", rs.getTimestamp("reextracted_at") == null ? null : rs.getTimestamp("reextracted_at").toInstant().toString());
        m.put("revoked_by", rs.getString("revoked_by"));
        m.put("revoked_at", rs.getTimestamp("revoked_at") == null ? null : rs.getTimestamp("revoked_at").toInstant().toString());
        m.put("revoke_reason", rs.getString("revoke_reason"));
        m.put("version", rs.getInt("version"));
        return m;
    }

    static String ext(String mime) {
        return switch (mime == null ? "" : mime.toLowerCase(java.util.Locale.ROOT)) {
            case "audio/mpeg", "audio/mp3" -> ".mp3";
            case "audio/wav", "audio/x-wav", "audio/wave" -> ".wav";
            case "audio/ogg" -> ".ogg";
            case "audio/flac" -> ".flac";
            case "audio/mp4", "audio/m4a", "audio/x-m4a" -> ".m4a";
            default -> ".bin";
        };
    }

    private static String str(Map<String, Object> in, String k) {
        return in != null && in.get(k) instanceof String s && !s.isBlank() ? s.strip() : null;
    }

    private static BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, com.basira.sdk.core.error.Msg.of("me.field", field));
    }
}
