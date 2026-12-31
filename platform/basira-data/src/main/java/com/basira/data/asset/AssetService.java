package com.basira.data.asset;

import com.basira.data.blob.BlobStore;
import com.basira.data.config.DataProperties;
import com.basira.data.domain.DataErrors;
import com.basira.data.event.DataEvents;
import com.basira.data.support.Guard;
import com.basira.data.support.OrgScope;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 原始层素材（《数据知识服务详细设计》5.2 原始层；与信源服务的约定见《信源服务详细设计》12.3）。
 * 状态：UPLOADING →（complete）STORED / DUPLICATE；UPLOADING →（reject）REJECTED；UPLOADING →（超时）EXPIRED。
 * 读写对象存储的步骤不放在数据库事务中。
 */
public class AssetService {

    private com.basira.data.projection.ProjectionQueue projection;

    /** 投影登记（启用 ES / Neo4j 时）。 */
    public void setProjection(com.basira.data.projection.ProjectionQueue projection) {
        this.projection = projection;
    }

    /**
     * 模型引擎处理作业的进度（{@code task.status-changed}）：开始处理 → PROCESSING，失败 → FAILED（原因为错误码），
     * 取消 → 回到 STORED。处理成功由写入机器结果改为 PROCESSED。已处理过的素材重新处理时状态不变（旧结果仍可用）。
     */
    public void jobStatus(String assetId, String status, String errorCode) {
        Instant now = clock.instant();
        int n = switch (status) {
            case "RUNNING" -> jdbc.update("""
                    UPDATE da_asset SET status = 'PROCESSING', status_reason = NULL, version = version + 1, updated_at = ?
                    WHERE id = ? AND status IN ('STORED', 'FAILED')""", Sql.ts(now), assetId);
            case "FAILED" -> jdbc.update("""
                    UPDATE da_asset SET status = 'FAILED', status_reason = ?, version = version + 1, updated_at = ?
                    WHERE id = ? AND status IN ('STORED', 'PROCESSING')""",
                    errorCode == null || errorCode.isBlank() ? "processing_failed" : clip(errorCode, 64), Sql.ts(now), assetId);
            case "CANCELLED" -> jdbc.update("""
                    UPDATE da_asset SET status = 'STORED', status_reason = NULL, version = version + 1, updated_at = ?
                    WHERE id = ? AND status = 'PROCESSING'""", Sql.ts(now), assetId);
            default -> 0;
        };
        if (n > 0 && projection != null) {
            projection.asset(assetId);
        }
    }


    private static final Logger log = LoggerFactory.getLogger(AssetService.class);
    static final Set<String> SOURCE_TYPES = Set.of("news", "osint", "audio", "document", "image", "search", "reference");
    private static final Pattern HASH = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SAFE_NAME = Pattern.compile("[^A-Za-z0-9._-]");
    static final Set<String> READABLE = Set.of("STORED", "PROCESSING", "PROCESSED", "FAILED", "ARCHIVED");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final BlobStore blobs;
    private final EventPublisher events;
    private final OrgScope orgScope;
    private final Clock clock;
    private final DataProperties props;

    public AssetService(JdbcTemplate jdbc, PlatformTransactionManager tm, BlobStore blobs, EventPublisher events,
                        OrgScope orgScope, Clock clock, DataProperties props) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(tm);
        this.blobs = blobs;
        this.events = events;
        this.orgScope = orgScope;
        this.clock = clock;
        this.props = props;
    }

    record Row(String id, String orgId, String status, String blobKey, String contentHash, Long sizeBytes,
               String mimeType, Long durationMs, String sourceType, String language, String classification,
               Instant capturedAt, String title, String duplicateOf) {
    }

    // ---------------------------------------------------------------- 登记

    /**
     * {@code POST /assets}。同组织同指纹已有有效素材时返回它（{@code existing}）；已有的仍在上传中时重新签发上传地址。
     * {@code urlScope}：见 {@link #audience}。
     */
    public Map<String, Object> register(Map<String, Object> in, String urlScope) {
        BasiraContext ctx = Guard.write();
        BlobStore.Audience audience = audience(ctx, urlScope);
        String sourceType = str(in, "source_type");
        String classification = str(in, "classification");
        String hash = str(in, "content_hash");
        Instant captured = instant(in.get("captured_at"));
        Long size = longOrNull(in.get("size_bytes"));
        Duration ttl = in.get("upload_ttl_seconds") == null ? props.getUpload().getDefaultTtl()
                : Duration.ofSeconds(longOrNull(in.get("upload_ttl_seconds")));
        Double lat = null;
        Double lng = null;
        if (in.get("geo") instanceof Map<?, ?> geo) {
            lat = dbl(geo.get("lat"));
            lng = dbl(geo.get("lng"));
        }
        Object meta = in.getOrDefault("metadata", Map.of());
        if (sourceType == null || !SOURCE_TYPES.contains(sourceType)) {
            throw bad("source_type");
        }
        if (classification == null || !props.getClassificationLevels().contains(classification)) {
            throw bad("classification");
        }
        if (hash != null && !HASH.matcher(hash).matches()) {
            throw bad("content_hash");
        }
        if (captured == null || captured.isAfter(clock.instant().plus(Duration.ofMinutes(5)))) {
            throw bad("captured_at");
        }
        if (size != null && size < 0) {
            throw bad("size_bytes");
        }
        if (ttl.isNegative() || ttl.compareTo(Duration.ofMinutes(1)) < 0 || ttl.compareTo(props.getUpload().getMaxTtl()) > 0) {
            throw bad("upload_ttl_seconds");
        }
        if ((lat == null) != (lng == null) || (lat != null && (Math.abs(lat) > 90 || Math.abs(lng) > 180))) {
            throw bad("geo");
        }
        if (!(meta instanceof Map<?, ?>)) {
            throw bad("metadata");
        }
        String title = str(in, "title");
        String language = str(in, "language");
        if ((title != null && title.length() > 2000) || (language != null && language.length() > 8)) {
            throw bad("title");
        }
        Instant now = clock.instant();
        Instant expires = now.plus(ttl);
        if (hash != null) {
            Map<String, Object> existing = tx.execute(s -> reuse(ctx.orgId(), hash, expires, audience));
            if (existing != null) {
                return existing;
            }
        }
        String id = Ids.next("AST");
        String key = blobKey(ctx.orgId(), now, id, fileName(meta, str(in, "mime_type")));
        Double fLat = lat;
        Double fLng = lng;
        try {
            tx.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO da_asset (id, org_id, source_type, source_id, source_ref, title, language, captured_at,
                      ingested_at, content_hash, blob_key, mime_type, size_bytes, classification, lat, lng, status,
                      upload_expires_at, metadata, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'UPLOADING', ?, ?, ?)""",
                    id, ctx.orgId(), sourceType, str(in, "source_id"), str(in, "source_ref"), title, language,
                    Sql.ts(captured), Sql.ts(now), hash, key, str(in, "mime_type"), size, classification, fLat, fLng,
                    Sql.ts(expires), Sql.jsonb(meta), Sql.ts(now)));
        } catch (DuplicateKeyException race) {
            // 并发登记同一内容：返回先登记的那条
            Map<String, Object> existing = tx.execute(s -> reuse(ctx.orgId(), hash, expires, audience));
            if (existing != null) {
                return existing;
            }
            throw race;
        }
        return ticket(id, blobs.presignPut(key, ttl, audience), expires, false);
    }

    private Map<String, Object> reuse(String orgId, String hash, Instant expires, BlobStore.Audience audience) {
        List<String[]> rows = jdbc.query("""
                SELECT id, status, blob_key FROM da_asset
                WHERE org_id = ? AND content_hash = ? AND status NOT IN ('REJECTED', 'EXPIRED', 'DUPLICATE') FOR UPDATE""",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}, orgId, hash);
        if (rows.isEmpty()) {
            return null;
        }
        String[] r = rows.get(0);
        if (!"UPLOADING".equals(r[1])) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", r[0]);
            m.put("existing", true);
            return m;
        }
        // 上一次登记后没有完成（例如信源实例中途故障）：延长有效期，重新签发上传地址
        jdbc.update("UPDATE da_asset SET upload_expires_at = ?, updated_at = ? WHERE id = ?",
                Sql.ts(expires), Sql.ts(clock.instant()), r[0]);
        return ticket(r[0], blobs.presignPut(r[2], Duration.between(clock.instant(), expires), audience), expires, false);
    }

    private static Map<String, Object> ticket(String id, URI url, Instant expires, boolean existing) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("upload_url", url.toString());
        m.put("upload_expires_at", expires.toString());
        m.put("existing", existing);
        return m;
    }

    static String blobKey(String orgId, Instant now, String id, String fileName) {
        var d = now.atZone(ZoneOffset.UTC);
        return "%s/%04d/%02d/%s/%s".formatted(orgId, d.getYear(), d.getMonthValue(), id, fileName);
    }

    /** 对象路径中的文件名只保留安全字符（原始文件名保存在 metadata 中）。 */
    static String fileName(Object meta, String mime) {
        String name = meta instanceof Map<?, ?> m && m.get("file_name") instanceof String s ? s : null;
        if (name == null || name.isBlank()) {
            return "application/json".equals(mime) ? "raw.json" : "content";
        }
        int dot = name.lastIndexOf('.');
        String ext = dot > 0 && name.substring(dot + 1).matches("[A-Za-z0-9]{1,8}") ? name.substring(dot + 1).toLowerCase() : null;
        String base = SAFE_NAME.matcher(ext == null ? name : name.substring(0, dot)).replaceAll("_");
        if (!base.matches(".*[A-Za-z0-9].*")) {
            base = "file";
        }
        base = base.replaceAll("^[._]+", "");
        if (base.length() > 80) {
            base = base.substring(0, 80);
        }
        return ext == null ? base : base + "." + ext;
    }

    // ---------------------------------------------------------------- 完成、拒收、过期

    /** {@code POST /assets/{id}/complete}：重复调用返回当前状态。 */
    public Map<String, Object> complete(String id, Map<String, Object> facts) {
        BasiraContext ctx = Guard.write();
        Row a = tx.execute(s -> own(id, ctx));
        if (!"UPLOADING".equals(a.status())) {
            if (READABLE.contains(a.status()) || "DUPLICATE".equals(a.status())) {
                return result(tx.execute(s -> own(id, ctx)));
            }
            throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.state", a.status()));
        }
        Long declared = longOrNull(facts.get("size_bytes"));
        Long duration = longOrNull(facts.get("duration_ms"));
        String mime = str(facts, "mime_type");
        long actual;
        String hash = a.contentHash();
        try {
            OptionalLong size = blobs.size(a.blobKey());
            if (size.isEmpty()) {
                throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.not_uploaded"));
            }
            actual = size.getAsLong();
            if (declared != null && declared != actual) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.asset.size", declared, actual));
            }
            if (hash == null) {
                hash = sha256(a.blobKey());
            }
        } catch (IOException e) {
            throw unavailable(e);
        }
        String fHash = hash;
        Row done = tx.execute(s -> {
            Row cur = own(id, ctx);
            if (!"UPLOADING".equals(cur.status())) {
                return cur; // 并发的另一次完成已处理
            }
            Instant now = clock.instant();
            String[] found = cur.contentHash() != null ? null : jdbc.query("""
                    SELECT id, classification FROM da_asset WHERE org_id = ? AND content_hash = ? AND id <> ?
                      AND status NOT IN ('REJECTED', 'EXPIRED', 'DUPLICATE', 'UPLOADING', 'ARCHIVED') LIMIT 1 FOR UPDATE""",
                    (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, ctx.orgId(), fHash, id)
                    .stream().findFirst().orElse(null);
            String dup = found == null ? null : found[0];
            if (dup != null) {
                // 同一内容以更高密级再次上传：原素材取较高的密级，不能让更高的密级因判重而失效（评审 Z04）
                List<String> levels = props.getClassificationLevels();
                if (cur.classification() != null && levels.indexOf(cur.classification()) > levels.indexOf(found[1])) {
                    jdbc.update("UPDATE da_asset SET classification = ?, version = version + 1, updated_at = ? WHERE id = ?",
                            cur.classification(), Sql.ts(now), dup);
                    events.publish(DataEvents.TOPIC, dup, "data.asset.reclassified", Map.of("asset_id", dup,
                            "org_id", ctx.orgId(), "from", found[1] == null ? "" : found[1], "to", cur.classification(),
                            "reason", "duplicate_upload", "duplicate_id", id, "actor_id", ctx.actorId()));
                }
                acquisition(dup, id, "DUPLICATE", now);
                jdbc.update("""
                        UPDATE da_asset SET status = 'DUPLICATE', duplicate_of = ?, content_hash = ?, size_bytes = ?,
                          status_reason = 'duplicate', upload_expires_at = NULL, version = version + 1, updated_at = ?
                        WHERE id = ?""", dup, fHash, actual, Sql.ts(now), id);
                return own(id, ctx);
            }
            jdbc.update("""
                    UPDATE da_asset SET status = 'STORED', content_hash = ?, size_bytes = ?,
                      mime_type = coalesce(?, mime_type), duration_ms = coalesce(?, duration_ms),
                      stored_at = ?, upload_expires_at = NULL, version = version + 1, updated_at = ?
                    WHERE id = ?""", fHash, actual, mime, duration, Sql.ts(now), Sql.ts(now), id);
            acquisition(id, id, "ORIGINAL", now);
            Row stored = own(id, ctx);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("asset_id", id);
            data.put("source_type", stored.sourceType());
            data.put("mime_type", stored.mimeType());
            data.put("language", stored.language());
            data.put("classification", stored.classification());
            data.put("size_bytes", stored.sizeBytes());
            data.put("duration_ms", stored.durationMs());
            data.put("captured_at", stored.capturedAt().toString());
            events.publish(DataEvents.TOPIC, id, "data.asset.stored", data);
            if (projection != null) {
                projection.asset(id);
            }
            return stored;
        });
        if ("DUPLICATE".equals(done.status())) {
            deleteQuietly(done.blobKey());
        }
        return result(done);
    }

    /** 记一条获取记录：取登记时的上传人、信源、密级、文件名和说明（评审 Z04）。 */
    private void acquisition(String assetId, String uploadAssetId, String kind, Instant now) {
        jdbc.update("""
                INSERT INTO da_asset_acquisition (id, org_id, asset_id, upload_asset_id, kind, uploader_id, source_id, classification,
                  file_name, description, created_at)
                SELECT ?, org_id, ?, id, ?, metadata->>'uploader_id', source_id, classification, metadata->>'file_name',
                  metadata->>'description', ? FROM da_asset WHERE id = ?""",
                Ids.next("ACQ"), assetId, kind, Sql.ts(now), uploadAssetId);
    }

    /** {@code GET /assets/{id}/acquisitions}：获取记录与元数据纠正记录（本组织）。 */
    public Map<String, Object> provenance(String id) {
        BasiraContext ctx = Guard.dataOrg();
        return tx.execute(s -> {
            own(id, ctx);
            List<Map<String, Object>> acq = jdbc.query("""
                    SELECT id, upload_asset_id, kind, uploader_id, source_id, classification, file_name, description, created_at
                    FROM da_asset_acquisition WHERE asset_id = ? ORDER BY created_at, id LIMIT 200""", (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                for (String c : List.of("id", "upload_asset_id", "kind", "uploader_id", "source_id", "classification", "file_name",
                        "description")) {
                    m.put(c, rs.getString(c));
                }
                m.put("created_at", Sql.iso(rs, "created_at"));
                return m;
            }, id);
            List<Map<String, Object>> cor = jdbc.query("""
                    SELECT id, field, old_value, new_value, reason, actor_id, approval_id, created_at
                    FROM da_asset_correction WHERE asset_id = ? ORDER BY created_at, id LIMIT 200""", (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                for (String c : List.of("id", "field", "old_value", "new_value", "reason", "actor_id", "approval_id")) {
                    m.put(c, rs.getString(c));
                }
                m.put("created_at", Sql.iso(rs, "created_at"));
                return m;
            }, id);
            return Map.<String, Object>of("acquisitions", acq, "corrections", cor);
        });
    }

    /**
     * {@code POST /assets/{id}/correct}：纠正素材的密级或语种（评审 Z04、Z17）。业务服务检查用户权限后代为写入，
     * {@code actor_id} 为操作人，{@code reason} 必填。密级只能是密级表中的值：升密立即生效；降密必须带审批单号
     * （{@code approval_id}，由业务服务在审批通过后提交）。语种为 2–3 位小写字母代码。每项修改记一条纠正记录并发出事件：
     * {@code data.asset.reclassified}（模型引擎据此更新未完成作业的密级、检查已外发的步骤）、{@code data.asset.corrected}。
     */
    public Map<String, Object> correct(String id, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        String reason = requiredText(in, "reason", 500);
        String actor = requiredText(in, "actor_id", 48);
        String approvalId = str(in, "approval_id");
        String classification = str(in, "classification");
        String language = str(in, "language");
        List<String> levels = props.getClassificationLevels();
        if (classification == null && language == null) {
            throw bad("classification");
        }
        if (classification != null && !levels.contains(classification)) {
            throw bad("classification");
        }
        if (language != null && !language.matches("[a-z]{2,3}")) {
            throw bad("language");
        }
        Map<String, Object> changed = tx.execute(st -> {
            Row cur = lockOwn(id, ctx);
            if (!READABLE.contains(cur.status())) {
                throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.state", cur.status()));
            }
            Instant now = clock.instant();
            Map<String, Object> out = new LinkedHashMap<>();
            if (classification != null && !classification.equals(cur.classification())) {
                boolean lower = levels.indexOf(classification) < levels.indexOf(cur.classification());
                if (lower && approvalId == null) {
                    throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.declassify_needs_approval"));
                }
                jdbc.update("UPDATE da_asset SET classification = ?, version = version + 1, updated_at = ? WHERE id = ?",
                        classification, Sql.ts(now), id);
                correction(ctx, id, "classification", cur.classification(), classification, reason, actor, approvalId, now);
                Map<String, Object> ev = new LinkedHashMap<>();
                ev.put("asset_id", id);
                ev.put("org_id", ctx.orgId());
                ev.put("from", cur.classification());
                ev.put("to", classification);
                ev.put("reason", "correction");
                ev.put("actor_id", actor);
                if (approvalId != null) {
                    ev.put("approval_id", approvalId);
                }
                events.publish(DataEvents.TOPIC, id, "data.asset.reclassified", ev);
                out.put("classification", Map.of("from", cur.classification(), "to", classification));
            }
            if (language != null && !language.equals(cur.language())) {
                jdbc.update("UPDATE da_asset SET language = ?, version = version + 1, updated_at = ? WHERE id = ?",
                        language, Sql.ts(now), id);
                correction(ctx, id, "language", cur.language(), language, reason, actor, null, now);
                out.put("language", Map.of("from", cur.language() == null ? "" : cur.language(), "to", language));
            }
            if (!out.isEmpty()) {
                Map<String, Object> ev = new LinkedHashMap<>(out);
                ev.put("asset_id", id);
                ev.put("actor_id", actor);
                events.publish(DataEvents.TOPIC, id, "data.asset.corrected", ev);
            }
            return out;
        });
        if (!changed.isEmpty() && projection != null) {
            projection.asset(id);
        }
        Map<String, Object> res = new LinkedHashMap<>(get(id));
        res.put("changed", changed);
        return res;
    }

    private void correction(BasiraContext ctx, String assetId, String field, String from, String to, String reason, String actor,
                            String approvalId, Instant now) {
        jdbc.update("""
                INSERT INTO da_asset_correction (id, org_id, asset_id, field, old_value, new_value, reason, actor_id, approval_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", Ids.next("COR"), ctx.orgId(), assetId, field, from, to, reason, actor,
                approvalId, Sql.ts(now));
    }

    private static Map<String, Object> result(Row r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.id());
        m.put("status", r.status());
        if ("DUPLICATE".equals(r.status())) {
            m.put("duplicate_of", r.duplicateOf());
        }
        return m;
    }

    /** {@code POST /assets/{id}/reject}：上传校验失败。重复调用无副作用。 */
    public Map<String, Object> reject(String id, String reason) {
        BasiraContext ctx = Guard.write();
        if (reason == null || reason.isBlank() || reason.length() > 200) {
            throw bad("reason");
        }
        Row r = tx.execute(s -> {
            Row cur = own(id, ctx);
            if ("REJECTED".equals(cur.status())) {
                return cur;
            }
            if (!"UPLOADING".equals(cur.status())) {
                throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.state", cur.status()));
            }
            jdbc.update("""
                    UPDATE da_asset SET status = 'REJECTED', status_reason = ?, upload_expires_at = NULL,
                      version = version + 1, updated_at = ? WHERE id = ?""", reason, Sql.ts(clock.instant()), id);
            return own(id, ctx);
        });
        deleteQuietly(r.blobKey());
        return result(r);
    }

    /** 上传地址过期后仍未完成的登记：标记 EXPIRED 并删除可能已上传的部分。返回处理条数。 */
    public int sweepExpired() {
        Instant before = clock.instant().minus(props.getUpload().getExpiryGrace());
        List<String[]> due = jdbc.query("SELECT id, org_id FROM da_expired_uploads(?, 500)",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, Sql.ts(before));
        int n = 0;
        for (String[] d : due) {
            try {
                String key = orgScope.call(d[1], () -> tx.execute(s -> {
                    List<String> k = jdbc.query("""
                            UPDATE da_asset SET status = 'EXPIRED', status_reason = 'upload_expired', upload_expires_at = NULL,
                              version = version + 1, updated_at = ?
                            WHERE id = ? AND org_id = ? AND status = 'UPLOADING' RETURNING blob_key""",
                            (rs, i) -> rs.getString(1), Sql.ts(clock.instant()), d[0], d[1]);
                    return k.isEmpty() ? null : k.get(0);
                }));
                if (key != null) {
                    deleteQuietly(key);
                    n++;
                }
            } catch (RuntimeException e) {
                log.warn("Cannot expire asset {}: {}", d[0], e.toString());
            }
        }
        return n;
    }

    // ---------------------------------------------------------------- 读取

    private static final Set<String> LISTABLE_TYPES = Set.of("news", "osint", "search", "document", "audio");
    private static final Set<String> LISTABLE_STATUSES = Set.of("STORED", "PROCESSING", "PROCESSED", "FAILED", "ARCHIVED");

    /**
     * {@code GET /assets?source_type=news}：按时间倒序浏览文本类素材（工作台“媒体信源”）。本组织和 PUBLIC 的素材都可见
     * （行级安全）。摘要优先取入库时记录的 {@code metadata.summary}，没有时取第一段正文；有机器翻译时一并返回。
     * 翻页用 {@code before}（上一页最后一条的 captured_at）。
     */
    public Map<String, Object> list(String sourceType, List<String> sourceIds, String q, String language, Object before, int limit) {
        return list(sourceType, sourceIds, q, language, null, null, before, limit);
    }

    /**
     * 同上，另可按素材状态、密级过滤（文档情报中心、音频分析台的文件列表）。默认不含已归档的素材。
     */
    public Map<String, Object> list(String sourceType, List<String> sourceIds, String q, String language, List<String> statuses,
                                    String classification, Object before, int limit) {
        return list(sourceType, sourceIds, null, q, language, statuses, classification, before, limit);
    }

    /** @param ids 只列出这些素材（最多 100 个；业务服务的风险队列按分数选出素材后取详情） */
    public Map<String, Object> list(String sourceType, List<String> sourceIds, List<String> ids, String q, String language,
                                    List<String> statuses, String classification, Object before, int limit) {
        Guard.dataOrg();
        if (ids != null && ids.size() > 100) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "ids"));
        }
        if (statuses != null && !statuses.isEmpty() && !LISTABLE_STATUSES.containsAll(statuses)) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "status"));
        }
        if (sourceType == null || !LISTABLE_TYPES.contains(sourceType)) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "source_type"));
        }
        if (sourceIds != null && sourceIds.size() > 100) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "source_id"));
        }
        String query = q == null || q.isBlank() ? null : q.strip();
        if (query != null && query.length() > 200) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "q"));
        }
        Instant until = Sql.instantOrNull(before);
        int n = Math.min(Math.max(1, limit), 100);
        StringBuilder sql = new StringBuilder("""
                SELECT a.id, a.org_id, a.source_id, a.source_ref, a.title, a.language, a.captured_at, a.status,
                       a.status_reason, a.mime_type, a.size_bytes, a.duration_ms, a.classification, a.ingested_at,
                       a.metadata->>'summary' AS summary, a.metadata->>'author' AS author,
                       a.metadata->>'description' AS description,
                       s.text AS seg_text, s.translation, s.translation_lang,
                       (SELECT t.translations FROM da_segment t WHERE t.asset_id = a.id AND t.superseded_by IS NULL
                          AND t.translations IS NOT NULL AND btrim(t.text) = btrim(a.title) ORDER BY t.seq LIMIT 1) AS title_translations,
                       (SELECT jsonb_object_agg(x.lang, x.body) FROM (
                          SELECT e.key AS lang, string_agg(e.value, E'\n\n' ORDER BY t.seq) AS body
                          FROM da_segment t, jsonb_each_text(t.translations) e
                          WHERE t.asset_id = a.id AND t.superseded_by IS NULL AND t.origin IS DISTINCT FROM 'ocr_image'
                          GROUP BY e.key) x) AS translations,
                       (SELECT string_agg(t.text, E'\n\n' ORDER BY t.seq) FROM da_segment t
                          WHERE t.asset_id = a.id AND t.superseded_by IS NULL AND t.origin = 'ocr_image') AS picture_text,
                       (SELECT jsonb_object_agg(x.lang, x.body) FROM (
                          SELECT e.key AS lang, string_agg(e.value, E'\n\n' ORDER BY t.seq) AS body
                          FROM da_segment t, jsonb_each_text(t.translations) e
                          WHERE t.asset_id = a.id AND t.superseded_by IS NULL AND t.origin = 'ocr_image'
                          GROUP BY e.key) x) AS picture_translations
                FROM da_asset a
                LEFT JOIN LATERAL (SELECT text, translation, translation_lang FROM da_segment
                                   WHERE asset_id = a.id AND superseded_by IS NULL ORDER BY seq LIMIT 1) s ON true
                WHERE a.source_type = ANY (?)""");
        // 文档情报中心同时列出上传的图片（扫描件照片、截图，由 OCR 识别文字）
        String[] types = "document".equals(sourceType) ? new String[] {"document", "image"} : new String[] {sourceType};
        List<Object> args = new java.util.ArrayList<>(List.of((Object) types));
        if (statuses != null && !statuses.isEmpty()) {
            sql.append(" AND a.status = ANY (?)");
            args.add(statuses.toArray(String[]::new));
        } else {
            sql.append(" AND a.status IN ('STORED', 'PROCESSING', 'PROCESSED', 'FAILED')");
        }
        if (classification != null && !classification.isBlank()) {
            sql.append(" AND a.classification = ?");
            args.add(classification);
        }
        if (sourceIds != null && !sourceIds.isEmpty()) {
            sql.append(" AND a.source_id = ANY (?)");
            args.add(sourceIds.toArray(String[]::new));
        }
        if (ids != null && !ids.isEmpty()) {
            sql.append(" AND a.id = ANY (?)");
            args.add(ids.toArray(String[]::new));
        }
        if (language != null && !language.isBlank()) {
            sql.append(" AND a.language = ?");
            args.add(language);
        }
        if (query != null) {
            sql.append(" AND (position(lower(?) in lower(coalesce(a.title, ''))) > 0"
                    + " OR position(lower(?) in lower(coalesce(a.metadata->>'summary', ''))) > 0"
                    + " OR position(lower(?) in lower(coalesce(a.metadata->>'description', ''))) > 0 OR a.id = ?)");
            args.add(query);
            args.add(query);
            args.add(query);
            args.add(query);
        }
        if (until != null) {
            sql.append(" AND a.captured_at < ?");
            args.add(Sql.ts(until));
        }
        sql.append(" ORDER BY a.captured_at DESC, a.id DESC LIMIT ?");
        args.add(n + 1);
        List<Map<String, Object>> rows = tx.execute(st -> jdbc.query(sql.toString(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("source_id", rs.getString("source_id"));
            m.put("url", rs.getString("source_ref"));
            m.put("title", rs.getString("title"));
            m.put("language", rs.getString("language"));
            m.put("captured_at", Sql.iso(rs, "captured_at"));
            m.put("status", rs.getString("status"));
            m.put("status_reason", rs.getString("status_reason"));
            m.put("mime_type", rs.getString("mime_type"));
            m.put("size_bytes", Sql.lng(rs, "size_bytes"));
            m.put("duration_ms", Sql.lng(rs, "duration_ms"));
            m.put("classification", rs.getString("classification"));
            m.put("ingested_at", Sql.iso(rs, "ingested_at"));
            m.put("description", rs.getString("description"));
            m.put("author", rs.getString("author"));
            String summary = rs.getString("summary");
            m.put("summary", summary != null ? summary : clip(rs.getString("seg_text"), 400));
            m.put("translation", clip(rs.getString("translation"), 400));
            m.put("translation_lang", rs.getString("translation_lang"));
            // 多语言译文：标题的译文，以及全文（各正文段按顺序连接，不含配图文字）的译文，前端按界面语言选用
            m.put("title_translations", Sql.map(rs, "title_translations"));
            Map<String, Object> full = Sql.map(rs, "translations");
            if (full != null) {
                full.replaceAll((k, v) -> clip((String) v, 2000));
            }
            m.put("translations", full);
            // 配图中识别出的文字（新闻配图 OCR）及其译文：不并入正文译文，单独给出，前端另列一节
            m.put("picture_text", clip(rs.getString("picture_text"), 2000));
            Map<String, Object> pic = Sql.map(rs, "picture_translations");
            if (pic != null) {
                pic.replaceAll((k, v) -> clip((String) v, 2000));
            }
            m.put("picture_translations", pic);
            return m;
        }, args.toArray()));
        boolean more = rows.size() > n;
        List<Map<String, Object>> items = more ? rows.subList(0, n) : rows;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("has_more", more);
        out.put("next_before", more ? items.get(items.size() - 1).get("captured_at") : null);
        return out;
    }

    private static String clip(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 可以归档的状态。处理中的素材先等处理结束（或取消作业）再归档。 */
    static final Set<String> ARCHIVABLE = Set.of("STORED", "PROCESSED", "FAILED");

    /**
     * {@code POST /assets/{id}/archive}：归档本组织的素材（业务服务检查用户权限后代为写入，{@code actor_id} 为操作人）。
     * 归档的素材不出现在列表（除非按“已归档”筛选）和检索中，不能重新处理；原文件、处理结果、图谱证据都保留，可以恢复。
     * 已归档时重复调用直接返回当前状态。
     */
    public Map<String, Object> archive(String id, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        String reason = requiredText(in, "reason", 500);
        String actor = requiredText(in, "actor_id", 40);
        Map<String, Object> out = tx.execute(st -> {
            Row cur = lockOwn(id, ctx);
            if ("ARCHIVED".equals(cur.status())) {
                return null;
            }
            if (!ARCHIVABLE.contains(cur.status())) {
                throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.archive_state", cur.status()));
            }
            Instant now = clock.instant();
            jdbc.update("""
                    UPDATE da_asset SET status = 'ARCHIVED', archived_from = status, archived_at = ?, archived_by = ?,
                      archive_reason = ?, version = version + 1, updated_at = ?
                    WHERE id = ?""", Sql.ts(now), actor, reason, Sql.ts(now), id);
            events.publish(DataEvents.TOPIC, id, "data.asset.archived",
                    Map.of("asset_id", id, "from_status", cur.status(), "actor_id", actor));
            return Map.of();
        });
        if (out != null && projection != null) {
            projection.asset(id);
        }
        return get(id);
    }

    /**
     * {@code POST /assets/{id}/restore}：恢复归档的素材，回到归档前的状态。归档期间又上传了同一文件（内容相同）时不能恢复，
     * 请改用新上传的那份。不是归档状态时直接返回当前状态。
     */
    public Map<String, Object> restore(String id, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        String actor = requiredText(in, "actor_id", 40);
        Map<String, Object> out = tx.execute(st -> {
            Row cur = lockOwn(id, ctx);
            if (!"ARCHIVED".equals(cur.status())) {
                return null;
            }
            if (cur.contentHash() != null) {
                List<String> same = jdbc.query("""
                        SELECT id FROM da_asset WHERE org_id = ? AND content_hash = ? AND id <> ?
                          AND status NOT IN ('REJECTED', 'EXPIRED', 'DUPLICATE', 'UPLOADING', 'ARCHIVED') LIMIT 1""",
                        (rs, i) -> rs.getString(1), ctx.orgId(), cur.contentHash(), id);
                if (!same.isEmpty()) {
                    throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.restore_duplicate", same.get(0)));
                }
            }
            Instant now = clock.instant();
            // 归档前在处理中的状态不会出现（不能归档）；早期直接改库归档、没有记录的按已处理恢复
            jdbc.update("""
                    UPDATE da_asset SET status = CASE WHEN archived_from IN ('STORED', 'PROCESSED', 'FAILED') THEN archived_from
                        WHEN EXISTS (SELECT 1 FROM da_machine_task t WHERE t.asset_id = da_asset.id) THEN 'PROCESSED' ELSE 'STORED' END,
                      archived_from = NULL, archived_at = NULL, archived_by = NULL, archive_reason = NULL,
                      version = version + 1, updated_at = ?
                    WHERE id = ?""", Sql.ts(now), id);
            events.publish(DataEvents.TOPIC, id, "data.asset.restored", Map.of("asset_id", id, "actor_id", actor));
            return Map.of();
        });
        if (out != null && projection != null) {
            projection.asset(id);
        }
        return get(id);
    }

    private Row lockOwn(String id, BasiraContext ctx) {
        List<Row> rows = jdbc.query("SELECT * FROM da_asset WHERE id = ? FOR UPDATE", (rs, i) -> row(rs), id);
        if (rows.isEmpty() || !rows.get(0).orgId().equals(ctx.orgId())) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
        return rows.get(0);
    }

    private static String requiredText(Map<String, Object> in, String key, int max) {
        String v = in == null ? null : str(in, key);
        if (v == null || v.isBlank() || v.strip().length() > max) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", key));
        }
        return v.strip();
    }

    public Map<String, Object> get(String id) {
        Guard.dataOrg();
        List<Map<String, Object>> rows = tx.execute(s -> {
            List<Map<String, Object>> r = jdbc.query("SELECT * FROM da_asset WHERE id = ?", (rs, i) -> view(rs), id);
            if (!r.isEmpty()) {
                // 当前机器结果的处理记录（各步骤的提供方、网络，是否经外部模型处理）
                List<Map<String, Object>> p = jdbc.query("""
                        SELECT processing FROM da_machine_task WHERE asset_id = ? AND superseded_by IS NULL
                        ORDER BY stored_at DESC LIMIT 1""",
                        (rs, i) -> rs.getString(1) == null ? null : Sql.map(rs, "processing"), id);
                r.get(0).put("processing", p.isEmpty() ? null : p.get(0));
            }
            return r;
        });
        if (rows.isEmpty()) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
        return rows.get(0);
    }

    /**
     * {@code GET /assets/{id}/download-url}。上传中的文件只有写原始层的服务能读（信源服务校验上传文件）。
     */
    public Map<String, Object> downloadUrl(String id, String urlScope) {
        BasiraContext ctx = Guard.dataOrg();
        BlobStore.Audience audience = audience(ctx, urlScope);
        Row a = tx.execute(s -> find(id));
        if (a == null) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
        boolean uploading = "UPLOADING".equals(a.status()) && ctx.isService() && ctx.hasPermission("data.raw:write")
                && a.orgId().equals(ctx.orgId());
        if (!READABLE.contains(a.status()) && !uploading) {
            throw new BasiraException(DataErrors.ASSET_STATE, Msg.of("data.asset.state", a.status()));
        }
        Duration ttl = props.getBlob().getDownloadTtl();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("url", blobs.presignGet(a.blobKey(), ttl, audience).toString());
        m.put("expires_at", clock.instant().plus(ttl).toString());
        return m;
    }

    /**
     * 预签名地址给谁用（{@code url_scope}）：缺省或 {@code public} 为对外地址（浏览器）；{@code internal} 为内网地址，
     * 只有服务调用方能要（服务自己上传、下载时用；服务转交给浏览器的地址仍要对外地址）。用户要 internal 时仍给对外地址，
     * 不泄露内网地址。其他取值视为请求不合法。
     */
    static BlobStore.Audience audience(BasiraContext ctx, String urlScope) {
        if (urlScope == null || urlScope.isBlank() || "public".equals(urlScope)) {
            return BlobStore.Audience.PUBLIC;
        }
        if (!"internal".equals(urlScope)) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "url_scope"));
        }
        return ctx.isService() ? BlobStore.Audience.INTERNAL : BlobStore.Audience.PUBLIC;
    }

    static Map<String, Object> view(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("source_type", rs.getString("source_type"));
        m.put("source_id", rs.getString("source_id"));
        m.put("source_ref", rs.getString("source_ref"));
        m.put("title", rs.getString("title"));
        m.put("language", rs.getString("language"));
        m.put("captured_at", Sql.iso(rs, "captured_at"));
        m.put("ingested_at", Sql.iso(rs, "ingested_at"));
        m.put("content_hash", rs.getString("content_hash"));
        m.put("mime_type", rs.getString("mime_type"));
        m.put("size_bytes", Sql.lng(rs, "size_bytes"));
        m.put("duration_ms", Sql.lng(rs, "duration_ms"));
        m.put("classification", rs.getString("classification"));
        Double lat = Sql.dbl(rs, "lat");
        m.put("geo", lat == null ? null : Map.of("lat", lat, "lng", rs.getDouble("lng")));
        m.put("status", rs.getString("status"));
        m.put("status_reason", rs.getString("status_reason"));
        m.put("duplicate_of", rs.getString("duplicate_of"));
        if ("ARCHIVED".equals(rs.getString("status"))) {
            m.put("archived_at", Sql.iso(rs, "archived_at"));
            m.put("archived_by", rs.getString("archived_by"));
            m.put("archive_reason", rs.getString("archive_reason"));
        }
        m.put("metadata", Sql.map(rs, "metadata"));
        return m;
    }

    private Row find(String id) {
        List<Row> rows = jdbc.query("SELECT * FROM da_asset WHERE id = ?", (rs, i) -> row(rs), id);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 本组织的素材（PUBLIC 素材对业务组织可读，但不能修改）。 */
    private Row own(String id, BasiraContext ctx) {
        Row r = find(id);
        if (r == null || !r.orgId().equals(ctx.orgId())) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
        return r;
    }

    private static Row row(ResultSet rs) throws SQLException {
        return new Row(rs.getString("id"), rs.getString("org_id"), rs.getString("status"), rs.getString("blob_key"),
                rs.getString("content_hash"), Sql.lng(rs, "size_bytes"), rs.getString("mime_type"),
                Sql.lng(rs, "duration_ms"), rs.getString("source_type"), rs.getString("language"),
                rs.getString("classification"), Sql.instant(rs, "captured_at"), rs.getString("title"),
                rs.getString("duplicate_of"));
    }

    private String sha256(String key) throws IOException {
        try (InputStream in = blobs.open(key);
             DigestInputStream d = new DigestInputStream(in, MessageDigest.getInstance("SHA-256"))) {
            d.transferTo(java.io.OutputStream.nullOutputStream());
            return HexFormat.of().formatHex(d.getMessageDigest().digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void deleteQuietly(String key) {
        try {
            blobs.delete(key);
        } catch (IOException | RuntimeException e) {
            // 文件残留不影响数据正确性：素材已不可读，存储桶的生命周期规则会再清理
            log.warn("Cannot delete object for rejected/expired asset: {}", e.toString());
        }
    }

    private static BasiraException unavailable(Exception e) {
        return new BasiraException(DataErrors.STORE_UNAVAILABLE, List.of(), Map.of("error", e.toString()), e);
    }

    static BasiraException bad(String field) {
        return new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", field));
    }

    static String str(Map<String, ?> m, String k) {
        Object v = m.get(k);
        return v == null ? null : v.toString().isBlank() ? null : v.toString();
    }

    static Long longOrNull(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.longValue();
        }
        try {
            return Long.parseLong(v.toString());
        } catch (NumberFormatException e) {
            throw bad(String.valueOf(v));
        }
    }

    static Double dbl(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.doubleValue();
        }
        try {
            return Double.parseDouble(v.toString());
        } catch (NumberFormatException e) {
            throw bad("geo");
        }
    }

    static Instant instant(Object v) {
        if (v == null) {
            return null;
        }
        try {
            return Instant.parse(v.toString());
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
