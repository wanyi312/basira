package com.basira.audit.export;

import com.basira.audit.chain.AnchorSigner;
import com.basira.audit.chain.AuditRecord;
import com.basira.audit.chain.Canonical;
import com.basira.audit.config.AuditProperties;
import com.basira.audit.domain.AuditErrors;
import com.basira.audit.query.AccessAudit;
import com.basira.audit.query.Criteria;
import com.basira.audit.query.QueryService;
import com.basira.audit.query.Scope;
import com.basira.audit.store.ObjectStore;
import com.basira.audit.support.Sql;
import com.basira.sdk.audit.AuditEvent;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 异步导出（4.3）：按申请时的查看范围和条件生成 JSONL 或 CSV 文件，附带签名的清单
 * （条件、范围、行数、文件摘要），上传到导出桶（7 天后自动删除）；下载地址只发给申请人，有效期 5 分钟。
 * 申请、下载都写安全级别的审计记录。
 */
public class ExportService {

    public static final String EXPORT = "audit.log:export";
    public static final String EXPORT_ORG = "audit.log:export-org";
    private static final Logger log = LoggerFactory.getLogger(ExportService.class);
    private static final int MAX_ATTEMPTS = 3;
    private static final String[] CSV_COLUMNS = {"audit_id", "occurred_at", "service", "actor_type", "actor_id",
            "actor_org_id", "actor_admin_type", "client_ip", "org_id", "action", "object_type", "object_id", "outcome",
            "level", "reason", "trace_id", "delegation_grant_id", "changes", "chain_id", "seq", "hash"};

    private final JdbcTemplate jdbc;
    private final JdbcTemplate cursor;
    private final TransactionTemplate tx;
    private final ObjectStore store;
    private final AnchorSigner signer;
    private final AccessAudit access;
    private final AuditProperties props;
    private final ObjectMapper json;
    private final Clock clock;

    public ExportService(DataSource ds, JdbcTemplate jdbc, TransactionTemplate tx, ObjectStore store, AnchorSigner signer,
                         AccessAudit access, AuditProperties props, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.cursor = new JdbcTemplate(ds);
        this.cursor.setFetchSize(1000);
        this.tx = tx;
        this.store = store;
        this.signer = signer;
        this.access = access;
        this.props = props;
        this.json = json;
        this.clock = clock;
    }

    /** 平台导出（安全审计员）按其查看范围；组织导出（组织管理员）只含本组织的范围。 */
    public Map<String, Object> request(Map<String, Object> body) {
        BasiraContext ctx = ContextHolder.require();
        Scope full = QueryService.scope();
        Scope scope;
        if (ctx.hasPermission(EXPORT) && (full.platform() || full.auditorOnly())) {
            scope = full;
        } else if (ctx.hasPermission(EXPORT_ORG) && full.org() != null) {
            scope = new Scope(full.self(), false, false, full.org());
        } else {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        Criteria c = Criteria.parse(body, Duration.ofDays(366));
        String format = body.get("format") == null ? "JSONL" : String.valueOf(body.get("format")).toUpperCase();
        if (!format.equals("JSONL") && !format.equals("CSV")) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", "format"));
        }
        if (store == null) {
            throw new BasiraException(AuditErrors.STORE_UNAVAILABLE);
        }
        String id = Ids.next("AEX");
        Instant now = clock.instant();
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO au_export (id, requested_by, requester_org, scope, criteria, format, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'QUEUED', ?)""", id, ctx.actorId(), ctx.orgId(), Sql.jsonb(scope.toMap()),
                Sql.jsonb(c.toMap()), format, Sql.ts(now)));
        Map<String, Object> criteria = new LinkedHashMap<>(c.toMap());
        criteria.put("format", format);
        access.record(scope.platform() || scope.auditorOnly() ? EXPORT : EXPORT_ORG, "audit_export", id,
                AuditEvent.Outcome.SUCCESS, null, criteria);
        return view(id, ctx);
    }

    /** 状态；已完成时附带 5 分钟有效的下载地址（每次取地址都记一条审计）。只有申请人能看到。 */
    public Map<String, Object> get(String id) {
        BasiraContext ctx = ContextHolder.require();
        Map<String, Object> v = view(id, ctx);
        if ("SUCCEEDED".equals(v.get("status")) && !Boolean.TRUE.equals(v.get("expired"))) {
            Duration ttl = props.getExport().getDownloadTtl();
            v.put("download_url", store.presignGet(props.getStore().getExportBucket(), (String) v.remove("file_key"), ttl).toString());
            v.put("manifest_url", store.presignGet(props.getStore().getExportBucket(), (String) v.remove("manifest_key"), ttl).toString());
            access.record("audit.log:export-download", "audit_export", id, AuditEvent.Outcome.SUCCESS, null, null);
        } else {
            v.remove("file_key");
            v.remove("manifest_key");
        }
        return v;
    }

    private Map<String, Object> view(String id, BasiraContext ctx) {
        List<Map<String, Object>> rows = tx.execute(s -> jdbc.query("SELECT * FROM au_export WHERE id = ? AND requested_by = ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("status", rs.getString("status"));
                    m.put("format", rs.getString("format"));
                    m.put("criteria", Sql.map(rs, "criteria"));
                    m.put("rows", Sql.lng(rs, "rows"));
                    m.put("file_sha256", rs.getString("file_sha256"));
                    m.put("error", rs.getString("error"));
                    m.put("created_at", Sql.iso(rs, "created_at"));
                    m.put("finished_at", Sql.iso(rs, "finished_at"));
                    Instant exp = Sql.instant(rs, "expires_at");
                    m.put("expires_at", exp == null ? null : exp.toString());
                    m.put("expired", exp != null && !clock.instant().isBefore(exp));
                    m.put("file_key", rs.getString("file_key"));
                    m.put("manifest_key", rs.getString("manifest_key"));
                    return m;
                }, id, ctx.actorId()));
        if (rows == null || rows.isEmpty()) {
            throw new BasiraException(AuditErrors.EXPORT_NOT_FOUND);
        }
        return rows.get(0);
    }

    // ---------- 后台执行（调用方以平台组织的服务身份执行） ----------

    /** 领取并执行一个排队中的导出任务；没有任务时返回 false。 */
    public boolean runOne() {
        String id = tx.execute(s -> {
            List<String> ids = jdbc.query("""
                    SELECT id FROM au_export WHERE status = 'QUEUED' ORDER BY created_at LIMIT 1 FOR UPDATE SKIP LOCKED""",
                    (rs, i) -> rs.getString(1));
            if (ids.isEmpty()) {
                return null;
            }
            jdbc.update("UPDATE au_export SET status = 'RUNNING', started_at = ?, attempts = attempts + 1 WHERE id = ?",
                    Sql.ts(clock.instant()), ids.get(0));
            return ids.get(0);
        });
        if (id == null) {
            return false;
        }
        try {
            execute(id);
        } catch (Exception e) {
            log.warn("Audit export {} failed: {}", id, e.toString());
            tx.executeWithoutResult(s -> jdbc.update("""
                    UPDATE au_export SET status = CASE WHEN attempts >= ? THEN 'FAILED' ELSE 'QUEUED' END, error = ?
                    WHERE id = ?""", MAX_ATTEMPTS, e.getClass().getSimpleName(), id));
        }
        return true;
    }

    /** 进程中断后停在 RUNNING 的任务重新排队。 */
    public int requeueStale(Duration olderThan) {
        return tx.execute(s -> jdbc.update("""
                UPDATE au_export SET status = CASE WHEN attempts >= ? THEN 'FAILED' ELSE 'QUEUED' END
                WHERE status = 'RUNNING' AND started_at < ?""", MAX_ATTEMPTS, Sql.ts(clock.instant().minus(olderThan))));
    }

    private void execute(String id) throws IOException {
        Map<String, Object> job = tx.execute(s -> jdbc.queryForMap(
                "SELECT format, scope::text AS scope, criteria::text AS criteria, requested_by, created_at FROM au_export WHERE id = ?", id));
        Map<String, Object> scopeMap = json.readValue((String) job.get("scope"), new TypeReference<>() { });
        Map<String, Object> criteriaMap = json.readValue((String) job.get("criteria"), new TypeReference<>() { });
        Scope scope = Scope.fromMap(scopeMap);
        Criteria c = Criteria.parse(new LinkedHashMap<>(criteriaMap), Duration.ofDays(366));
        String format = (String) job.get("format");
        List<Object> args = new ArrayList<>();
        String sql = "SELECT * FROM au_record WHERE " + c.sql(args) + " AND " + scope.sql(args)
                + " ORDER BY occurred_at, chain_id, seq LIMIT ?";
        long max = props.getExport().getMaxRows();
        args.add(max + 1);
        Path file = Files.createTempFile(Path.of(props.getExport().getWorkDir()), "audit-export-", ".tmp");
        try {
            long[] rows = {0};
            MessageDigest md = sha256();
            try (OutputStream raw = Files.newOutputStream(file);
                 DigestOutputStream dos = new DigestOutputStream(raw, md);
                 BufferedWriter w = new BufferedWriter(new OutputStreamWriter(dos, StandardCharsets.UTF_8))) {
                if (format.equals("CSV")) {
                    w.write('﻿');
                    w.write(String.join(",", CSV_COLUMNS));
                    w.write("\r\n");
                }
                tx.executeWithoutResult(s -> cursor.query(sql, rs -> {
                    if (rows[0] >= max) {
                        throw new IllegalStateException("too many rows");
                    }
                    AuditRecord r = AuditRecord.row(rs);
                    try {
                        w.write(format.equals("CSV") ? csv(r) : Canonical.json(r.view(true)));
                        w.write(format.equals("CSV") ? "\r\n" : "\n");
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                    rows[0]++;
                }, args.toArray()));
            }
            String sha = HexFormat.of().formatHex(md.digest());
            String ext = format.equals("CSV") ? "csv" : "jsonl";
            String fileKey = "exports/" + id + "/records." + ext;
            String manifestKey = "exports/" + id + "/manifest.json";
            Map<String, Object> manifest = new LinkedHashMap<>();
            manifest.put("export_id", id);
            manifest.put("requested_by", job.get("requested_by"));
            manifest.put("scope", scopeMap);
            manifest.put("criteria", criteriaMap);
            manifest.put("format", format);
            manifest.put("rows", rows[0]);
            manifest.put("file", "records." + ext);
            manifest.put("sha256", sha);
            manifest.put("generated_at", clock.instant().toString());
            String payload = Canonical.json(manifest);
            Map<String, Object> signed = new LinkedHashMap<>();
            signed.put("manifest", payload);
            signed.put("key_id", signer.keyId());
            signed.put("signature", signer.canSign() ? signer.sign(payload) : null);
            String bucket = props.getStore().getExportBucket();
            store.put(bucket, fileKey, file, format.equals("CSV") ? "text/csv; charset=utf-8" : "application/x-ndjson");
            store.put(bucket, manifestKey, Canonical.json(signed).getBytes(StandardCharsets.UTF_8), "application/json");
            Instant done = clock.instant();
            tx.executeWithoutResult(s -> jdbc.update("""
                    UPDATE au_export SET status = 'SUCCEEDED', rows = ?, file_key = ?, file_sha256 = ?, manifest_key = ?,
                      finished_at = ?, expires_at = ?, error = NULL WHERE id = ?""", rows[0], fileKey, sha, manifestKey,
                    Sql.ts(done), Sql.ts(done.plus(props.getExport().getRetention())), id));
        } catch (IllegalStateException e) {
            tx.executeWithoutResult(s -> jdbc.update(
                    "UPDATE au_export SET status = 'FAILED', error = 'ROW_LIMIT', finished_at = ? WHERE id = ?",
                    Sql.ts(clock.instant()), id));
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static String csv(AuditRecord r) {
        Map<String, Object> v = r.view(true);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < CSV_COLUMNS.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            Object x = v.get(CSV_COLUMNS[i]);
            String s = x == null ? "" : String.valueOf(x);
            // 防止表格软件把内容当作公式执行
            if (!s.isEmpty() && "=+-@\t\r".indexOf(s.charAt(0)) >= 0) {
                s = "'" + s;
            }
            sb.append('"').append(s.replace("\"", "\"\"")).append('"');
        }
        return sb.toString();
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
