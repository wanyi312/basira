package com.basira.audit.chain;

import com.basira.audit.alert.AlertService;
import com.basira.audit.support.Sql;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 哈希链与锚点校验（2.3）。按接收时间确定每条链在范围内的序号区间，再按序号逐条检查：
 * 序号连续（发现删除）、上一条哈希一致（发现调换顺序、插入）、重算哈希一致（发现篡改）；
 * 范围内的每日锚点核对签名和各链末端。结果写入 {@code au_verification}，失败时发出紧急告警。
 * 只读一遍数据（游标逐行读取），不在内存中保存整段记录。
 */
public class ChainVerifier {

    private static final int MAX_PROBLEMS = 50;
    /** 某条链某个序号的哈希：在线记录，或已归档记录的索引。 */
    private static final String HASH_OF = """
            SELECT hash FROM au_record WHERE chain_id = ? AND seq = ?
            UNION ALL SELECT hash FROM au_archived_seq WHERE chain_id = ? AND seq = ? LIMIT 1""";

    private final JdbcTemplate jdbc;
    private final JdbcTemplate cursor;
    private final TransactionTemplate tx;
    private final AnchorSigner signer;
    private final AlertService alerts;
    private final ObjectMapper json;
    private final Clock clock;

    public ChainVerifier(DataSource ds, JdbcTemplate jdbc, TransactionTemplate tx, AnchorSigner signer, AlertService alerts,
                         ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.cursor = new JdbcTemplate(ds);
        this.cursor.setFetchSize(1000);
        this.tx = tx;
        this.signer = signer;
        this.alerts = alerts;
        this.json = json;
        this.clock = clock;
    }

    /** 调用方须以平台组织的服务（或安全审计员）身份执行。 */
    public Map<String, Object> verify(Instant from, Instant to, String triggeredBy) {
        List<Map<String, Object>> problems = new ArrayList<>();
        long[] checked = {0};
        tx.executeWithoutResult(s -> {
            List<Integer> chains = jdbc.query("SELECT chain_id FROM au_chain_head ORDER BY chain_id", (rs, i) -> rs.getInt(1));
            for (int chain : chains) {
                verifyChain(chain, from, to, problems, checked);
            }
        });
        int anchors = verifyAnchors(from, to, problems);
        boolean pass = problems.isEmpty();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("records", checked[0]);
        detail.put("anchors", anchors);
        detail.put("problems", problems.size() > MAX_PROBLEMS ? problems.subList(0, MAX_PROBLEMS) : problems);
        Long id = tx.execute(s -> {
            Long vid = jdbc.queryForObject("""
                    INSERT INTO au_verification (scope_from, scope_to, triggered_by, result, detail, finished_at)
                    VALUES (?, ?, ?, ?, ?, ?) RETURNING id""", Long.class, Sql.ts(from), Sql.ts(to), triggeredBy,
                    pass ? "PASS" : "FAIL", Sql.jsonb(detail), Sql.ts(clock.instant()));
            if (!pass) {
                alerts.raise("SEC-AUDIT-CHAIN", "critical", Map.of("verification_id", vid, "first_problem", problems.get(0)),
                        "verification:" + vid, List.of(), null);
            }
            return vid;
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("result", pass ? "PASS" : "FAIL");
        out.putAll(detail);
        return out;
    }

    private void verifyChain(int chain, Instant from, Instant to, List<Map<String, Object>> problems, long[] checked) {
        Map<String, Object> range = jdbc.queryForMap("""
                SELECT min(seq) AS lo, max(seq) AS hi FROM au_record WHERE chain_id = ? AND received_at >= ? AND received_at < ?""",
                chain, Sql.ts(from), Sql.ts(to));
        if (range.get("lo") == null) {
            return;
        }
        long lo = ((Number) range.get("lo")).longValue();
        long hi = ((Number) range.get("hi")).longValue();
        String[] prev = {AuditRecord.GENESIS};
        if (lo > 1) {
            List<String> p = jdbc.query(HASH_OF, (rs, i) -> rs.getString(1), chain, lo - 1, chain, lo - 1);
            if (p.isEmpty()) {
                problem(problems, chain, lo - 1, "MISSING");
                prev[0] = null;
            } else {
                prev[0] = p.get(0);
            }
        }
        long[] expected = {lo};
        cursor.query("SELECT * FROM au_record WHERE chain_id = ? AND seq BETWEEN ? AND ? ORDER BY seq", rs -> {
            AuditRecord r = AuditRecord.row(rs);
            checked[0]++;
            while (expected[0] < r.seq()) {
                // 已归档（满保留期后移出在线库）的记录不算缺失，用归档索引中的哈希衔接
                long missing = expected[0]++;
                List<String> archived = jdbc.query("SELECT hash FROM au_archived_seq WHERE chain_id = ? AND seq = ?",
                        (x, i) -> x.getString(1), chain, missing);
                if (archived.isEmpty()) {
                    problem(problems, chain, missing, "MISSING");
                    prev[0] = null;
                } else {
                    prev[0] = archived.get(0);
                }
            }
            if (r.seq() < expected[0]) {
                problem(problems, chain, r.seq(), "DUPLICATE_SEQ");
                return;
            }
            if (prev[0] != null && !prev[0].equals(r.prevHash())) {
                problem(problems, chain, r.seq(), "PREV_HASH_MISMATCH");
            }
            if (!HashChain.hash(chain, r.seq(), r.prevHash(), r).equals(r.hash())) {
                problem(problems, chain, r.seq(), "HASH_MISMATCH");
            }
            prev[0] = r.hash();
            expected[0] = r.seq() + 1;
        }, chain, lo, hi);
        if (expected[0] <= hi) {
            for (long s = expected[0]; s <= hi && problems.size() <= MAX_PROBLEMS; s++) {
                problem(problems, chain, s, "MISSING");
            }
        }
    }

    private int verifyAnchors(Instant from, Instant to, List<Map<String, Object>> problems) {
        LocalDate d0 = LocalDate.ofInstant(from, ZoneOffset.UTC);
        LocalDate d1 = LocalDate.ofInstant(to, ZoneOffset.UTC);
        List<Map<String, Object>> rows = tx.execute(s -> jdbc.queryForList(
                "SELECT day, payload, signature, key_id, chain_heads::text AS heads FROM au_anchor WHERE day BETWEEN ? AND ?",
                java.sql.Date.valueOf(d0), java.sql.Date.valueOf(d1)));
        for (Map<String, Object> a : rows) {
            String day = String.valueOf(a.get("day"));
            if (!signer.verify((String) a.get("key_id"), (String) a.get("payload"), (String) a.get("signature"))) {
                problems.add(Map.of("anchor", day, "problem", "BAD_SIGNATURE"));
                continue;
            }
            List<Map<String, Object>> heads;
            try {
                heads = json.readValue((String) a.get("heads"), new TypeReference<>() { });
            } catch (Exception e) {
                problems.add(Map.of("anchor", day, "problem", "UNREADABLE"));
                continue;
            }
            if (!Canonical.json(Map.of("day", day, "chain_heads", heads)).equals(a.get("payload"))) {
                problems.add(Map.of("anchor", day, "problem", "PAYLOAD_MISMATCH"));
                continue;
            }
            for (Map<String, Object> h : heads) {
                int chain = ((Number) h.get("chain_id")).intValue();
                long seq = ((Number) h.get("seq")).longValue();
                List<String> hash = tx.execute(s -> jdbc.query(HASH_OF, (rs, i) -> rs.getString(1), chain, seq, chain, seq));
                if (hash == null || hash.isEmpty() || !hash.get(0).equals(h.get("hash"))) {
                    problems.add(Map.of("anchor", day, "chain_id", chain, "seq", seq, "problem", "HEAD_MISMATCH"));
                }
            }
        }
        return rows.size();
    }

    private static void problem(List<Map<String, Object>> problems, int chain, long seq, String what) {
        problems.add(Map.of("chain_id", chain, "seq", seq, "problem", what));
    }
}
