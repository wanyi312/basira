package com.basira.biz.rule;

import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 规则执行失败记录（评审 Z58）：规则执行抛出异常（ERROR）或正则超时（TIMEOUT，按未命中处理）时记下规则、主体和重试所需的输入，
 * 在工作台“告警规则 → 执行失败”中查看，可以重试或忽略。同一规则、同一主体未处理的失败只保留一条（再次失败时累计次数）。
 */
public class RuleFailures {

    private static final Logger log = LoggerFactory.getLogger(RuleFailures.class);
    private static final int MAX_INPUT_CHARS = 200_000;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private Runnable onRecord = () -> { };

    public RuleFailures(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 记录时回调（计数指标用）。 */
    public void setOnRecord(Runnable onRecord) {
        this.onRecord = onRecord;
    }

    /** 记录失败。记录本身失败只写日志，不影响规则执行。 */
    public void record(AlertRuleRef rule, String type, String kind, String subjectKey, String error, Map<String, Object> input) {
        try {
            onRecord.run();
            String org = ContextHolder.require().orgId();
            String in = Sql.jsonb(input).getValue();
            Map<String, Object> stored = input;
            if (in != null && in.length() > MAX_INPUT_CHARS) {
                stored = Map.of("truncated", true); // 输入过大：只记失败，不能重试
            }
            String err = error == null ? null : error.substring(0, Math.min(500, error.length()));
            int n = jdbc.update("""
                    UPDATE biz_rule_failure SET attempts = attempts + 1, error = ?, kind = ?, input = ?, created_at = ?
                    WHERE org_id = ? AND rule_id = ? AND subject_key = ? AND status = 'NEW'""",
                    err, kind, Sql.jsonb(stored), Sql.ts(clock.instant()), org, rule.id(), subjectKey);
            if (n == 0) {
                jdbc.update("""
                        INSERT INTO biz_rule_failure (id, org_id, rule_id, rule_name, rule_type, kind, subject_key, error, input, attempts,
                          created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?)""", Ids.next("RLF"), org, rule.id(), rule.name(), type, kind,
                        subjectKey, err, Sql.jsonb(stored), Sql.ts(clock.instant()));
            }
        } catch (RuntimeException e) {
            log.error("Cannot record failure of rule {} on {}: {}", rule.id(), subjectKey, e.toString());
        }
    }

    public record AlertRuleRef(String id, String name) {
    }

    public List<Map<String, Object>> list(String status) {
        return jdbc.query("""
                SELECT id, rule_id, rule_name, rule_type, kind, subject_key, error, status, attempts, created_at, resolved_at, resolved_by,
                  jsonb_exists(input, 'truncated') AS truncated
                FROM biz_rule_failure WHERE status = coalesce(?, status) ORDER BY created_at DESC LIMIT 200""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            for (String c : List.of("id", "rule_id", "rule_name", "rule_type", "kind", "subject_key", "error", "status", "resolved_by")) {
                m.put(c, rs.getString(c));
            }
            m.put("attempts", rs.getInt("attempts"));
            m.put("created_at", Sql.iso(rs, "created_at"));
            m.put("resolved_at", Sql.iso(rs, "resolved_at"));
            m.put("retryable", !rs.getBoolean("truncated"));
            return m;
        }, status);
    }

    public long countNew() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM biz_rule_failure WHERE status = 'NEW'", Long.class);
        return n == null ? 0 : n;
    }

    /** 取出待重试的失败（加锁）。 */
    public Map<String, Object> claim(String id) {
        List<Map<String, Object>> l = jdbc.query("""
                SELECT id, rule_id, rule_type, subject_key, status, input::text AS input FROM biz_rule_failure WHERE id = ? FOR UPDATE""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("rule_id", rs.getString("rule_id"));
                    m.put("rule_type", rs.getString("rule_type"));
                    m.put("subject_key", rs.getString("subject_key"));
                    m.put("status", rs.getString("status"));
                    m.put("input", Sql.map(rs, "input"));
                    return m;
                }, id);
        if (l.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        if (!"NEW".equals(l.get(0).get("status"))) {
            throw new BasiraException(BizErrors.STATE, com.basira.sdk.core.error.Msg.of("biz.rule-failure.state", l.get(0).get("status")));
        }
        return l.get(0);
    }

    public void resolve(String id, String status) {
        Instant now = clock.instant();
        jdbc.update("UPDATE biz_rule_failure SET status = ?, resolved_at = ?, resolved_by = ? WHERE id = ? AND status = 'NEW'",
                status, Sql.ts(now), ContextHolder.require().actorId(), id);
    }
}
