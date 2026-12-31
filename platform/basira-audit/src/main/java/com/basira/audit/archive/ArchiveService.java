package com.basira.audit.archive;

import com.basira.audit.alert.AlertService;
import com.basira.audit.chain.AnchorSigner;
import com.basira.audit.chain.AuditRecord;
import com.basira.audit.chain.Canonical;
import com.basira.audit.chain.HashChain;
import com.basira.audit.config.AuditProperties;
import com.basira.audit.domain.AuditErrors;
import com.basira.audit.store.ObjectStore;
import com.basira.audit.support.Sql;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 审计记录归档（审计服务详细设计第 7 章）。满在线保留期（默认 12 个月）的月分区：
 * <ol>
 *   <li>全量校验：每条记录重算哈希，上一条哈希与链上前一条（在线或已归档）一致；</li>
 *   <li>导出为 gzip 压缩的 JSONL（含链号、序号、哈希），连同该月的锚点写入清单，清单用审计签名密钥签名；</li>
 *   <li>写入归档桶，开启对象锁定（合规模式，保留期内不能删除、覆盖）；</li>
 *   <li>记录已归档的（链、序号、哈希），然后卸载并删除分区（表所有者函数，只允许删除满保留期、已归档的分区）。</li>
 * </ol>
 * 查看归档时由安全审计员恢复：下载、核对文件摘要和每条记录的哈希，写入临时表，7 天后清除。
 */
public class ArchiveService {

    private static final Logger log = LoggerFactory.getLogger(ArchiveService.class);
    private static final DateTimeFormatter YM = DateTimeFormatter.ofPattern("yyyyMM");
    private static final int MAX_PROBLEMS = 20;

    private final DataSource ds;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ObjectStore store;
    private final AnchorSigner signer;
    private final AlertService alerts;
    private final AuditProperties props;
    private final ObjectMapper json;
    private final Clock clock;

    public ArchiveService(DataSource ds, JdbcTemplate jdbc, TransactionTemplate tx, ObjectStore store, AnchorSigner signer,
                          AlertService alerts, AuditProperties props, ObjectMapper json, Clock clock) {
        this.ds = ds;
        this.jdbc = jdbc;
        this.tx = tx;
        this.store = store;
        this.signer = signer;
        this.alerts = alerts;
        this.props = props;
        this.json = json;
        this.clock = clock;
    }

    public boolean available() {
        return store != null && props.getArchive().isEnabled();
    }

    public List<Map<String, Object>> list() {
        return tx.execute(s -> jdbc.queryForList("""
                SELECT to_char(month, 'YYYY-MM') AS month, partition_name, status, rows, file_key, file_sha256,
                       manifest_key, to_char(retain_until AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS retain_until, error,
                       to_char(created_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS created_at, to_char(archived_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS archived_at,
                       (SELECT count(*) FROM au_archive_restore r WHERE r.archive_month = a.month) AS restored_rows
                FROM au_archive a ORDER BY month DESC"""));
    }

    /** 满保留期、尚未归档的月分区（按月份从早到晚）。 */
    public List<LocalDate> dueMonths() {
        LocalDate cutoff = YearMonth.now(clock.withZone(ZoneOffset.UTC)).minusMonths(props.getArchive().getOnlineMonths())
                .atDay(1);
        List<String> parts = tx.execute(s -> jdbc.queryForList("""
                SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid
                JOIN pg_class p ON p.oid = i.inhparent
                WHERE p.relname = 'au_record' AND c.relname ~ '^au_record_[0-9]{6}$' ORDER BY c.relname""", String.class));
        List<LocalDate> out = new ArrayList<>();
        for (String p : parts == null ? List.<String>of() : parts) {
            LocalDate m = YearMonth.parse(p.substring("au_record_".length()), YM).atDay(1);
            if (m.isBefore(cutoff)) {
                out.add(m);
            }
        }
        return out;
    }

    /** 归档所有到期的月分区；某个月失败时继续处理后面的月份（失败记录在 au_archive 并告警）。 */
    public List<Map<String, Object>> archiveDue() {
        if (!available()) {
            return List.of();
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (LocalDate m : dueMonths()) {
            results.add(archive(m));
        }
        return results;
    }

    public Map<String, Object> archive(LocalDate month) {
        if (props.getArchive().getOnlineMonths() < 12) {
            throw new IllegalStateException("audit.archive.online-months must be at least 12");
        }
        String partition = "au_record_" + month.format(YM);
        String status = tx.execute(s -> jdbc.query("SELECT status FROM au_archive WHERE month = ?",
                (rs, i) -> rs.getString(1), java.sql.Date.valueOf(month)).stream().findFirst().orElse(null));
        if ("ARCHIVED".equals(status)) {
            return dropPartition(month, partition);
        }
        Path file = null;
        try {
            file = Files.createTempFile(Path.of(props.getExport().getWorkDir()), "audit-archive-", ".jsonl.gz");
            Exported e = exportAndVerify(month, partition, file);
            if (!e.problems().isEmpty()) {
                fail(month, partition, "verification failed: " + e.problems().get(0));
                alerts.raise("SEC-AUDIT-CHAIN", "critical", Map.of("archive_month", month.toString(),
                        "first_problem", e.problems().get(0)), "archive:" + month, List.of(), null);
                return Map.of("month", month.toString(), "status", "FAILED", "problems", e.problems());
            }
            Instant retainUntil = clock.instant().atZone(ZoneOffset.UTC).plusYears(props.getArchive().getRetainYears())
                    .toInstant();
            String base = "archive/" + month.getYear() + "/" + partition;
            String fileKey = base + ".jsonl.gz";
            String manifestKey = base + ".manifest.json";
            byte[] manifest = manifest(month, partition, e, fileKey, retainUntil);
            put(fileKey, file, retainUntil);
            put(manifestKey, manifest, retainUntil);
            tx.executeWithoutResult(s -> {
                jdbc.update("""
                        INSERT INTO au_archive (month, partition_name, status, rows, file_key, file_sha256, manifest_key,
                          retain_until, created_at, archived_at) VALUES (?, ?, 'ARCHIVED', ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (month) DO UPDATE SET status = 'ARCHIVED', rows = EXCLUDED.rows,
                          file_key = EXCLUDED.file_key, file_sha256 = EXCLUDED.file_sha256,
                          manifest_key = EXCLUDED.manifest_key, retain_until = EXCLUDED.retain_until, error = NULL,
                          archived_at = EXCLUDED.archived_at""",
                        java.sql.Date.valueOf(month), partition, e.rows(), fileKey, e.sha256(), manifestKey,
                        Sql.ts(retainUntil), Sql.ts(clock.instant()), Sql.ts(clock.instant()));
                List<Object[]> batch = new ArrayList<>();
                for (long[] k : e.index().keySet()) {
                    batch.add(new Object[]{(short) k[0], k[1], e.index().get(k), java.sql.Date.valueOf(month)});
                    if (batch.size() == 1000) {
                        insertIndex(batch);
                        batch.clear();
                    }
                }
                insertIndex(batch);
            });
            log.info("Archived audit partition {}: {} record(s) to {}", partition, e.rows(), fileKey);
            Map<String, Object> out = new LinkedHashMap<>(dropPartition(month, partition));
            out.put("rows", e.rows());
            out.put("file_key", fileKey);
            return out;
        } catch (IOException | RuntimeException ex) {
            log.error("Archiving {} failed", partition, ex);
            fail(month, partition, ex.toString());
            return Map.of("month", month.toString(), "status", "FAILED", "error", ex.toString());
        } finally {
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // 临时文件
                }
            }
        }
    }

    private void insertIndex(List<Object[]> batch) {
        if (!batch.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO au_archived_seq (chain_id, seq, hash, month) VALUES (?, ?, ?, ?)", batch);
        }
    }

    private Map<String, Object> dropPartition(LocalDate month, String partition) {
        Boolean dropped = tx.execute(s -> jdbc.queryForObject("SELECT au_drop_archived_partition(?, ?)", Boolean.class,
                java.sql.Date.valueOf(month), props.getArchive().getOnlineMonths()));
        if (Boolean.TRUE.equals(dropped)) {
            log.info("Dropped archived audit partition {}", partition);
        }
        return Map.of("month", month.toString(), "status", "ARCHIVED", "partition_dropped", Boolean.TRUE.equals(dropped));
    }

    private void fail(LocalDate month, String partition, String error) {
        tx.executeWithoutResult(s -> jdbc.update("""
                INSERT INTO au_archive (month, partition_name, status, error, created_at) VALUES (?, ?, 'FAILED', ?, ?)
                ON CONFLICT (month) DO UPDATE SET status = 'FAILED', error = EXCLUDED.error
                WHERE au_archive.status <> 'ARCHIVED'""",
                java.sql.Date.valueOf(month), partition, error.length() > 2000 ? error.substring(0, 2000) : error,
                Sql.ts(clock.instant())));
    }

    private record Exported(long rows, String sha256, Map<long[], String> index, Map<Integer, long[]> chains,
                            List<Map<String, Object>> problems) {
    }

    /** 逐行读取分区（游标），校验并写入压缩文件。 */
    private Exported exportAndVerify(LocalDate month, String partition, Path file) throws IOException {
        MessageDigest sha = sha256();
        Map<long[], String> index = new TreeMap<>((a, b) -> a[0] != b[0] ? Long.compare(a[0], b[0]) : Long.compare(a[1], b[1]));
        Map<Integer, long[]> chains = new TreeMap<>();
        List<Map<String, Object>> problems = new ArrayList<>();
        long[] rows = {0};
        JdbcTemplate cursor = new JdbcTemplate(ds);
        cursor.setFetchSize(1000);
        try (var out = new BufferedWriter(new OutputStreamWriter(new GZIPOutputStream(
                new DigestOutputStream(Files.newOutputStream(file), sha)), StandardCharsets.UTF_8))) {
            tx.executeWithoutResult(s -> cursor.query("""
                    SELECT r.*, coalesce(p.hash, a.hash) AS expected_prev FROM au_record r
                    LEFT JOIN au_record p ON p.chain_id = r.chain_id AND p.seq = r.seq - 1
                    LEFT JOIN au_archived_seq a ON a.chain_id = r.chain_id AND a.seq = r.seq - 1
                    WHERE r.occurred_at >= ? AND r.occurred_at < ?
                    ORDER BY r.chain_id, r.seq""", rs -> {
                AuditRecord r = AuditRecord.row(rs);
                String expectedPrev = r.seq() == 1 ? AuditRecord.GENESIS : rs.getString("expected_prev");
                if (!HashChain.hash(r.chainId(), r.seq(), r.prevHash(), r).equals(r.hash())) {
                    problem(problems, r, "HASH_MISMATCH");
                }
                if (expectedPrev == null) {
                    problem(problems, r, "PREVIOUS_MISSING");
                } else if (!expectedPrev.equals(r.prevHash())) {
                    problem(problems, r, "PREV_HASH_MISMATCH");
                }
                index.put(new long[]{r.chainId(), r.seq()}, r.hash());
                chains.merge(r.chainId(), new long[]{r.seq(), r.seq(), 1},
                        (x, y) -> new long[]{Math.min(x[0], y[0]), Math.max(x[1], y[1]), x[2] + 1});
                rows[0]++;
                try {
                    out.write(Canonical.json(r.view(true)));
                    out.write('\n');
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }, Sql.ts(month.atStartOfDay(ZoneOffset.UTC).toInstant()),
                    Sql.ts(month.plusMonths(1).atStartOfDay(ZoneOffset.UTC).toInstant())));
        }
        return new Exported(rows[0], HexFormat.of().formatHex(sha.digest()), index, chains, problems);
    }

    private byte[] manifest(LocalDate month, String partition, Exported e, String fileKey, Instant retainUntil) {
        LocalDate end = month.plusMonths(1);
        List<Map<String, Object>> anchors = tx.execute(s -> jdbc.queryForList("""
                SELECT day::text AS day, payload, signature, key_id FROM au_anchor WHERE day >= ? AND day < ? ORDER BY day""",
                java.sql.Date.valueOf(month), java.sql.Date.valueOf(end)));
        List<Map<String, Object>> chains = new ArrayList<>();
        e.chains().forEach((c, v) -> chains.add(Map.of("chain_id", c, "min_seq", v[0], "max_seq", v[1], "records", v[2])));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("month", month.toString());
        body.put("partition", partition);
        body.put("rows", e.rows());
        body.put("file_key", fileKey);
        body.put("file_sha256", e.sha256());
        body.put("chains", chains);
        body.put("anchors", anchors);
        body.put("retain_until", retainUntil.toString());
        body.put("created_at", clock.instant().toString());
        String payload = Canonical.json(body);
        Map<String, Object> signed = new LinkedHashMap<>();
        signed.put("payload", payload);
        signed.put("key_id", signer.keyId());
        signed.put("signature", signer.canSign() ? signer.sign(payload) : null);
        return Canonical.json(signed).getBytes(StandardCharsets.UTF_8);
    }

    private void put(String key, Path file, Instant retainUntil) throws IOException {
        if (props.getArchive().isObjectLock()) {
            store.putLocked(props.getArchive().getBucket(), key, file, "application/gzip", retainUntil);
        } else {
            store.put(props.getArchive().getBucket(), key, file, "application/gzip");
        }
    }

    private void put(String key, byte[] body, Instant retainUntil) throws IOException {
        if (props.getArchive().isObjectLock()) {
            store.putLocked(props.getArchive().getBucket(), key, body, "application/json", retainUntil);
        } else {
            store.put(props.getArchive().getBucket(), key, body, "application/json");
        }
    }

    /**
     * 恢复某月的归档供查看：下载、核对文件摘要，逐条重算哈希并与归档索引核对，全部通过后写入临时表。
     *
     * @return 恢复的条数
     */
    public Map<String, Object> restore(LocalDate month) {
        if (store == null) {
            throw new BasiraException(AuditErrors.STORE_UNAVAILABLE);
        }
        Map<String, Object> a = tx.execute(s -> jdbc.queryForList(
                "SELECT status, file_key, file_sha256, rows FROM au_archive WHERE month = ?", java.sql.Date.valueOf(month))
                .stream().findFirst().orElse(null));
        if (a == null || !"ARCHIVED".equals(a.get("status"))) {
            throw new BasiraException(AuditErrors.ARCHIVE_NOT_FOUND);
        }
        Path file = null;
        try {
            file = Files.createTempFile(Path.of(props.getExport().getWorkDir()), "audit-restore-", ".jsonl.gz");
            store.get(props.getArchive().getBucket(), (String) a.get("file_key"), file);
            MessageDigest sha = sha256();
            try (var in = new DigestInputStream(Files.newInputStream(file), sha)) {
                in.transferTo(java.io.OutputStream.nullOutputStream());
            }
            if (!HexFormat.of().formatHex(sha.digest()).equals(a.get("file_sha256"))) {
                throw new BasiraException(AuditErrors.ARCHIVE_TAMPERED, Msg.of("audit.archive.digest"));
            }
            List<AuditRecord> records = new ArrayList<>();
            try (var in = new BufferedReader(new InputStreamReader(new GZIPInputStream(Files.newInputStream(file)),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = in.readLine()) != null) {
                    if (!line.isBlank()) {
                        records.add(fromJson(json.readValue(line, new TypeReference<Map<String, Object>>() { })));
                    }
                }
            }
            if (records.size() != ((Number) a.get("rows")).longValue()) {
                throw new BasiraException(AuditErrors.ARCHIVE_TAMPERED, Msg.of("audit.archive.count"));
            }
            Map<String, String> indexed = new java.util.HashMap<>();
            tx.executeWithoutResult(s -> jdbc.query("SELECT chain_id, seq, hash FROM au_archived_seq WHERE month = ?",
                    rs -> {
                        indexed.put(rs.getInt(1) + ":" + rs.getLong(2), rs.getString(3));
                    }, java.sql.Date.valueOf(month)));
            for (AuditRecord r : records) {
                String h = HashChain.hash(r.chainId(), r.seq(), r.prevHash(), r);
                if (!h.equals(r.hash()) || !h.equals(indexed.get(r.chainId() + ":" + r.seq()))) {
                    throw new BasiraException(AuditErrors.ARCHIVE_TAMPERED, Msg.of("audit.archive.record",
                            r.chainId(), r.seq()));
                }
            }
            Instant now = clock.instant();
            tx.executeWithoutResult(s -> {
                jdbc.update("DELETE FROM au_archive_restore WHERE archive_month = ?", java.sql.Date.valueOf(month));
                List<Object[]> batch = new ArrayList<>();
                for (AuditRecord r : records) {
                    batch.add(new Object[]{r.chainId(), r.seq(), r.auditId(), Sql.ts(r.occurredAt()), Sql.ts(r.receivedAt()),
                            r.service(), r.producerInstance(), r.producerSeq(), r.traceId(), r.actorType(), r.actorId(),
                            r.actorOrgId(), Sql.array(r.actorRoles()), r.actorAdminType(), r.clientIp(), r.userAgent(),
                            r.delegationGrantId(), r.orgId(), r.action(), r.objectType(), r.objectId(), r.outcome(),
                            r.level(), r.reason(), r.changes(), r.prevHash(), r.hash(), java.sql.Date.valueOf(month),
                            Timestamp.from(now)});
                    if (batch.size() == 500) {
                        insertRestored(batch);
                        batch.clear();
                    }
                }
                insertRestored(batch);
            });
            return Map.of("month", month.toString(), "rows", records.size(), "verified", true,
                    "expires_at", now.plus(props.getArchive().getRestoreTtl()).toString());
        } catch (IOException e) {
            throw new BasiraException(AuditErrors.STORE_UNAVAILABLE);
        } finally {
            if (file != null) {
                try {
                    Files.deleteIfExists(file);
                } catch (IOException ignored) {
                    // 临时文件
                }
            }
        }
    }

    private void insertRestored(List<Object[]> batch) {
        if (batch.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                INSERT INTO au_archive_restore (chain_id, seq, audit_id, occurred_at, received_at, service, producer_instance,
                  producer_seq, trace_id, actor_type, actor_id, actor_org_id, actor_roles, actor_admin_type, client_ip,
                  user_agent, delegation_grant_id, org_id, action, object_type, object_id, outcome, level, reason, changes,
                  prev_hash, hash, archive_month, restored_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", batch);
    }

    /** 查看已恢复的归档记录。安全审计员看不到自己的操作（与在线查看范围一致）。 */
    public List<Map<String, Object>> restored(LocalDate month, String excludeActor, String actorId, String action,
                                              String orgId, int limit, int offset) {
        return tx.execute(s -> jdbc.queryForList("""
                SELECT audit_id, to_char(occurred_at AT TIME ZONE 'UTC', 'YYYY-MM-DD"T"HH24:MI:SS"Z"') AS occurred_at, service, actor_type, actor_id, actor_org_id, org_id, action, object_type,
                       object_id, outcome, level, reason, client_ip, trace_id, chain_id, seq
                FROM au_archive_restore WHERE archive_month = ? AND actor_id <> ?
                  AND (?::text IS NULL OR actor_id = ?) AND (?::text IS NULL OR action LIKE ? || '%')
                  AND (?::text IS NULL OR org_id = ?)
                ORDER BY occurred_at, chain_id, seq LIMIT ? OFFSET ?""",
                java.sql.Date.valueOf(month), excludeActor, actorId, actorId, action, action, orgId, orgId,
                Math.min(Math.max(limit, 1), 500), Math.max(offset, 0)));
    }

    /** 清除过期的恢复副本。 */
    public int purgeRestored() {
        Instant cutoff = clock.instant().minus(props.getArchive().getRestoreTtl());
        Integer n = tx.execute(s -> jdbc.update("DELETE FROM au_archive_restore WHERE restored_at < ?", Sql.ts(cutoff)));
        return n == null ? 0 : n;
    }

    @SuppressWarnings("unchecked")
    static AuditRecord fromJson(Map<String, Object> m) {
        return new AuditRecord(((Number) m.get("chain_id")).intValue(), ((Number) m.get("seq")).longValue(),
                (String) m.get("audit_id"), Instant.parse((String) m.get("occurred_at")),
                Instant.parse((String) m.get("received_at")), (String) m.get("service"),
                (String) m.get("producer_instance"), ((Number) m.get("producer_seq")).longValue(),
                (String) m.get("trace_id"), (String) m.get("actor_type"), (String) m.get("actor_id"),
                (String) m.get("actor_org_id"), (List<String>) m.get("actor_roles"), (String) m.get("actor_admin_type"),
                (String) m.get("client_ip"), (String) m.get("user_agent"), (String) m.get("delegation_grant_id"),
                (String) m.get("org_id"), (String) m.get("action"), (String) m.get("object_type"),
                (String) m.get("object_id"), (String) m.get("outcome"), (String) m.get("level"), (String) m.get("reason"),
                (String) m.get("changes"), (String) m.get("prev_hash"), (String) m.get("hash"));
    }

    private static void problem(List<Map<String, Object>> problems, AuditRecord r, String what) {
        if (problems.size() < MAX_PROBLEMS) {
            problems.add(Map.of("chain_id", r.chainId(), "seq", r.seq(), "problem", what));
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
