package com.basira.source.upload;

import com.basira.sdk.audit.AuditEvent;
import com.basira.sdk.audit.AuditEvents;
import com.basira.sdk.audit.AuditSink;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import com.basira.source.config.SourceProperties;
import com.basira.source.data.DataClient;
import com.basira.source.domain.SourceErrors;
import com.basira.source.support.OrgScope;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ExecutorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 用户上传（《信源服务详细设计》3.4）。发起时检查扩展名、大小、密级、配额，在数据/知识服务登记素材并取得预签名上传地址；
 * 上传完成后异步校验真实类型、实际大小、音频时长、病毒，通过后确认素材，失败时拒收并通知上传人。
 */
public class UploadService {

    private static final Logger log = LoggerFactory.getLogger(UploadService.class);
    private static final int HEAD_BYTES = 64 * 1024;

    public record Started(String uploadId, String assetId, String uploadUrl, Instant expiresAt) {
    }

    /** 拒收原因（写入记录和事件；界面按代码显示对应语言的说明）。 */
    public enum Reason { NOT_UPLOADED, TYPE_MISMATCH, TOO_LARGE, DAMAGED, TOO_LONG, VIRUS, EXPIRED }

    private final JdbcTemplate jdbc;
    private final DataClient data;
    private final UploadPolicy policy;
    private final MediaProbe media;
    private final VirusScanner scanner;
    private final EventPublisher events;
    private final AuditEvents auditEvents;
    private final AuditSink auditSink;
    private final OrgScope orgScope;
    private final TransactionTemplate tx;
    private final ExecutorService executor;
    private final Clock clock;
    private final SourceProperties.Upload cfg;

    public UploadService(JdbcTemplate jdbc, DataClient data, UploadPolicy policy, MediaProbe media, VirusScanner scanner,
                         EventPublisher events, AuditEvents auditEvents, AuditSink auditSink, OrgScope orgScope,
                         PlatformTransactionManager tm, ExecutorService executor, Clock clock, SourceProperties props) {
        this.jdbc = jdbc;
        this.data = data;
        this.policy = policy;
        this.media = media;
        this.scanner = scanner;
        this.events = events;
        this.auditEvents = auditEvents;
        this.auditSink = auditSink;
        this.orgScope = orgScope;
        this.tx = new TransactionTemplate(tm);
        this.executor = executor;
        this.clock = clock;
        this.cfg = props.getUpload();
    }

    // ---------- 发起 ----------

    public Started start(BasiraContext ctx, String fileName, long sizeBytes, String classification, String description) {
        return start(ctx, fileName, sizeBytes, classification, description, null);
    }

    /**
     * @param language 上传人声明的源语种（ISO 639，如 ar、fa、ur）；为空时由模型识别。转写、翻译把它作为提示。
     */
    public Started start(BasiraContext ctx, String fileName, long sizeBytes, String classification, String description,
                         String language) {
        return start(ctx, fileName, sizeBytes, classification, description, language, null);
    }

    /**
     * @param capturedAt 原始采集时间（评审 Z37：原来一律记为上传时刻，印证和告警据此按时间计算会出错）。
     *                   不填时记为上传时刻，并在元数据中标 {@code captured_at_unknown}；不能晚于当前时刻。
     */
    public Started start(BasiraContext ctx, String fileName, long sizeBytes, String classification, String description,
                         String language, String capturedAt) {
        Instant captured = null;
        if (capturedAt != null && !capturedAt.isBlank()) {
            try {
                captured = Instant.parse(capturedAt.strip());
            } catch (java.time.format.DateTimeParseException e) {
                throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.captured_at"));
            }
            if (captured.isAfter(clock.instant().plusSeconds(300)) || captured.isBefore(Instant.parse("1900-01-01T00:00:00Z"))) {
                throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.captured_at"));
            }
        }
        String lang = language == null || language.isBlank() ? null : language.strip().toLowerCase(java.util.Locale.ROOT);
        if (lang != null && !lang.matches("[a-z]{2,3}")) {
            throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.language"));
        }
        String name = fileName == null ? "" : fileName.strip();
        if (name.isEmpty() || name.length() > 255 || name.contains("/") || name.contains("\\") || name.chars().anyMatch(c -> c < 0x20)) {
            throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.file_name"));
        }
        String ext = FileTypes.extension(name);
        FileTypes.Type type = FileTypes.byExtension(ext)
                .orElseThrow(() -> new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.type", ext)));
        long max = maxBytes(type.category());
        if (sizeBytes <= 0 || sizeBytes > max) {
            throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.size", max / (1024 * 1024)));
        }
        UploadPolicy.Policy p = policy.of(ctx.orgId());
        if (classification == null || classification.isBlank()) {
            throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.classification_required"));
        }
        if (!policy.allowed(classification, p.maxClassification())) {
            throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.upload.classification", p.maxClassification()));
        }
        Instant now = clock.instant();
        Instant dayStart = LocalDate.ofInstant(now, ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant();
        Long used = jdbc.queryForObject("""
                SELECT COALESCE(sum(COALESCE(actual_bytes, size_bytes)), 0) FROM src_upload
                WHERE org_id = ? AND created_at >= ? AND status NOT IN ('REJECTED', 'EXPIRED') AND duplicate_of IS NULL""",
                Long.class, ctx.orgId(), Timestamp.from(dayStart));
        if (used + sizeBytes > p.dailyBytes()) {
            throw new BasiraException(SourceErrors.UPLOAD_QUOTA, Map.of("used_bytes", used, "limit_bytes", p.dailyBytes()));
        }
        String id = Ids.next("UPL");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("upload_id", id);
        meta.put("uploader_id", ctx.actorId());
        meta.put("file_name", name);
        if (description != null && !description.isBlank()) {
            meta.put("description", description.strip());
        }
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("source_type", type.category());
        asset.put("title", name);
        if (lang != null) {
            asset.put("language", lang);
        }
        asset.put("captured_at", (captured == null ? now : captured).toString());
        if (captured == null) {
            meta.put("captured_at_unknown", true);
        }
        asset.put("mime_type", type.mime());
        asset.put("size_bytes", sizeBytes);
        asset.put("classification", classification);
        asset.put("status", "UPLOADING");
        asset.put("upload_ttl_seconds", cfg.getUrlTtl().toSeconds());
        asset.put("metadata", meta);
        DataClient.AssetTicket t = data.register(ctx.orgId(), asset, false); // 上传地址交给浏览器（对外地址）
        Instant expires = t.uploadExpiresAt() != null ? t.uploadExpiresAt() : now.plus(cfg.getUrlTtl());
        jdbc.update("""
                INSERT INTO src_upload (id, org_id, asset_id, uploader_id, file_name, description, category, declared_type,
                  size_bytes, classification, status, created_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'UPLOADING', ?, ?)""",
                id, ctx.orgId(), t.id(), ctx.actorId(), name, description, type.category(), ext, sizeBytes, classification,
                Timestamp.from(now), Timestamp.from(expires));
        return new Started(id, t.id(), t.uploadUrl(), expires);
    }

    // ---------- 完成 ----------

    /** 上传人确认上传完成，开始校验（异步）。重复调用返回当前状态。 */
    public Map<String, Object> complete(BasiraContext ctx, String id) {
        Map<String, Object> u = view(ctx, id);
        String status = (String) u.get("status");
        if ("UPLOADING".equals(status)) {
            if (clock.instant().isAfter((Instant) u.get("expires_at"))) {
                throw new BasiraException(SourceErrors.UPLOAD_STATE);
            }
            int n = jdbc.update("""
                    UPDATE src_upload SET status = 'VALIDATING', validating_since = ? WHERE id = ? AND status = 'UPLOADING'""",
                    Timestamp.from(clock.instant()), id);
            if (n > 0) {
                submit(ctx.orgId(), id);
            }
            return view(ctx, id);
        }
        if ("VALIDATING".equals(status) || "ACCEPTED".equals(status)) {
            return u;
        }
        throw new BasiraException(SourceErrors.UPLOAD_STATE);
    }

    /** 本人或本组织有上传权限的人可以查看（同组织由行级安全保证）。上传完成前只有本人可以操作。 */
    public Map<String, Object> view(BasiraContext ctx, String id) {
        List<Map<String, Object>> r = jdbc.query("""
                SELECT id, asset_id, uploader_id, file_name, category, declared_type, detected_type, size_bytes, actual_bytes,
                  duration_ms, classification, status, reject_reason, duplicate_of, created_at, expires_at, finished_at
                FROM src_upload WHERE id = ?""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("asset_id", rs.getString("asset_id"));
            m.put("uploader_id", rs.getString("uploader_id"));
            m.put("file_name", rs.getString("file_name"));
            m.put("category", rs.getString("category"));
            m.put("declared_type", rs.getString("declared_type"));
            m.put("detected_type", rs.getString("detected_type"));
            m.put("size_bytes", rs.getLong("size_bytes"));
            m.put("actual_bytes", rs.getObject("actual_bytes"));
            m.put("duration_ms", rs.getObject("duration_ms"));
            m.put("classification", rs.getString("classification"));
            m.put("status", rs.getString("status"));
            m.put("reject_reason", rs.getString("reject_reason"));
            m.put("duplicate_of", rs.getString("duplicate_of"));
            m.put("created_at", rs.getTimestamp("created_at").toInstant());
            m.put("expires_at", rs.getTimestamp("expires_at").toInstant());
            Timestamp f = rs.getTimestamp("finished_at");
            m.put("finished_at", f == null ? null : f.toInstant());
            return m;
        }, id);
        if (r.isEmpty() || !ctx.actorId().equals(r.get(0).get("uploader_id"))) {
            throw new BasiraException(SourceErrors.UPLOAD_NOT_FOUND);
        }
        return r.get(0);
    }

    // ---------- 校验 ----------

    void submit(String orgId, String id) {
        executor.submit(() -> {
            try {
                orgScope.run(orgId, () -> validate(id));
            } catch (RuntimeException e) {
                log.warn("Validation of upload {} failed, will retry: {}", id, e.toString());
            }
        });
    }

    /** 校验一个上传。扫描器、数据服务不可用时抛出异常，保持 VALIDATING，由 {@link #sweep()} 稍后重试。 */
    public void validate(String id) {
        Map<String, Object> u = jdbc.queryForMap("""
                SELECT org_id, asset_id, uploader_id, file_name, category, declared_type, size_bytes, status, attempts
                FROM src_upload WHERE id = ?""", id);
        if (!"VALIDATING".equals(u.get("status"))) {
            return;
        }
        jdbc.update("UPDATE src_upload SET attempts = attempts + 1, validating_since = ? WHERE id = ?",
                Timestamp.from(clock.instant()), id);
        String org = (String) u.get("org_id");
        String assetId = (String) u.get("asset_id");
        String ext = (String) u.get("declared_type");
        String category = (String) u.get("category");
        URI url = data.downloadUrl(org, assetId);
        DataClient.Head head = data.head(url, HEAD_BYTES);
        if (head == null || head.totalBytes() == 0) {
            reject(u, id, Reason.NOT_UPLOADED, null);
            return;
        }
        Optional<FileTypes.Type> detected = FileTypes.detect(head.bytes());
        jdbc.update("UPDATE src_upload SET detected_type = ?, actual_bytes = ? WHERE id = ?",
                detected.map(FileTypes.Type::mime).orElse("unknown"), head.totalBytes(), id);
        if (detected.isEmpty() || !detected.get().extensions().contains(ext)) {
            reject(u, id, Reason.TYPE_MISMATCH, detected.map(FileTypes.Type::mime).orElse("unknown"));
            return;
        }
        // 实际大小不能超过上限，也不能超过发起时声明的大小（配额按声明计算）
        if (head.totalBytes() > maxBytes(category) || head.totalBytes() > ((Number) u.get("size_bytes")).longValue()) {
            reject(u, id, Reason.TOO_LARGE, String.valueOf(head.totalBytes()));
            return;
        }
        Long duration = null;
        if ("audio".equals(category)) {
            OptionalLong d = media.durationMs(url);
            if (d.isEmpty()) {
                reject(u, id, Reason.DAMAGED, null);
                return;
            }
            if (d.getAsLong() > cfg.getMaxAudioDuration().toMillis()) {
                reject(u, id, Reason.TOO_LONG, String.valueOf(d.getAsLong()));
                return;
            }
            duration = d.getAsLong();
        }
        String virus;
        try (InputStream in = data.open(url)) {
            virus = scanner.scan(in);
        } catch (IOException e) {
            throw new IllegalStateException("Virus scan unavailable: " + e.getMessage(), e);
        }
        if (virus != null) {
            reject(u, id, Reason.VIRUS, virus);
            return;
        }
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("size_bytes", head.totalBytes());
        facts.put("mime_type", detected.get().mime());
        if (duration != null) {
            facts.put("duration_ms", duration);
        }
        // 内容与已有素材相同：上传照常完成，但记下原素材并告知上传人（原素材已取较高的密级）
        String duplicateOf = data.complete(org, assetId, facts);
        jdbc.update("""
                UPDATE src_upload SET status = 'ACCEPTED', duration_ms = ?, finished_at = ?, duplicate_of = ?
                WHERE id = ? AND status = 'VALIDATING'""",
                duration, Timestamp.from(clock.instant()), duplicateOf, id);
    }

    private void reject(Map<String, Object> u, String id, Reason reason, String detail) {
        String org = (String) u.get("org_id");
        data.reject(org, (String) u.get("asset_id"), reason.name());
        BasiraContext ctx = ContextHolder.require();
        tx.executeWithoutResult(s -> {
            int n = jdbc.update("""
                    UPDATE src_upload SET status = ?, reject_reason = ?, reject_detail = ?, finished_at = ?
                    WHERE id = ? AND status IN ('UPLOADING', 'VALIDATING')""",
                    reason == Reason.EXPIRED ? "EXPIRED" : "REJECTED", reason.name(), detail, Timestamp.from(clock.instant()), id);
            if (n == 0 || reason == Reason.EXPIRED) {
                return;
            }
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("upload_id", id);
            d.put("asset_id", u.get("asset_id"));
            d.put("file_name", u.get("file_name"));
            d.put("uploader_id", u.get("uploader_id"));
            d.put("reason", reason.name());
            events.publish("source.events", id, "source.upload.rejected", d);
            if (reason == Reason.VIRUS) {
                // 发现病毒属于安全事件：记审计（与状态变更同一事务）
                auditSink.sendInTransaction(auditEvents.build(ctx, org, "source.upload:virus-detected", "upload", id,
                        AuditEvent.Outcome.DENIED, "VIRUS", Map.of("signature", List.of(detail),
                                "uploader_id", List.of(String.valueOf(u.get("uploader_id"))),
                                "file_name", List.of(String.valueOf(u.get("file_name")))), AuditEvent.Level.SECURITY));
            }
        });
        log.info("Upload {} rejected: {}", id, reason);
    }

    // ---------- 后台 ----------

    /** 上传地址过期而未完成的，标记 EXPIRED；校验中断的重新校验，重试次数用完则拒收。 */
    public int sweep() {
        Instant stuck = clock.instant().minus(cfg.getRevalidateAfter());
        List<Map<String, Object>> due = jdbc.queryForList("SELECT id, org_id FROM src_due_uploads(?)", Timestamp.from(stuck));
        for (Map<String, Object> r : due) {
            String id = (String) r.get("id");
            String org = (String) r.get("org_id");
            try {
                orgScope.run(org, () -> {
                    Map<String, Object> u = jdbc.queryForMap("""
                            SELECT org_id, asset_id, uploader_id, file_name, status, attempts FROM src_upload WHERE id = ?""", id);
                    if ("UPLOADING".equals(u.get("status"))) {
                        reject(u, id, Reason.EXPIRED, null);
                    } else if (((Number) u.get("attempts")).intValue() >= cfg.getMaxAttempts()) {
                        log.error("Upload {} could not be validated after {} attempts", id, u.get("attempts"));
                        reject(u, id, Reason.DAMAGED, "validation attempts exhausted");
                    } else {
                        validate(id);
                    }
                });
            } catch (RuntimeException e) {
                log.warn("Upload {} sweep failed: {}", id, e.toString());
            }
        }
        return due.size();
    }

    private long maxBytes(String category) {
        return "audio".equals(category) ? cfg.getMaxAudioBytes() : cfg.getMaxOtherBytes();
    }
}
