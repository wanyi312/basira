package com.basira.biz.alert;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.rule.RuleDef;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 告警规则（4.2）：{@code DRAFT → PENDING_APPROVAL → PUBLISHED → DISABLED}。修改已发布的规则生成新的草稿版本，
 * 审批通过后替换旧版本（旧版本 RETIRED）。规则属于组织；航迹规则对公共航迹生效，命中后告警归该组织。
 */
public class AlertRuleService implements ApprovalHandler {

    public static final String EDIT = "biz.alert-rule:edit";
    public static final String SUBMIT = "biz.alert-rule:submit";
    public static final String BIZ_TYPE = "alert_rule_publish";

    /** 已发布的规则。 */
    public record Rule(String id, int version, String orgId, RuleDef def) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectProvider<ApprovalEngine> approvals;
    private final ObjectMapper json;
    private final Clock clock;
    private final com.basira.sdk.event.EventPublisher events;

    public AlertRuleService(JdbcTemplate jdbc, ObjectProvider<ApprovalEngine> approvals, ObjectMapper json, Clock clock,
                            com.basira.sdk.event.EventPublisher events) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.json = json;
        this.clock = clock;
        this.events = events;
    }

    /** 规则发布、启用、停用后发出 biz.alert-rule.changed，航迹规则缓存随即刷新（评审 R6-D20，原来最长 30 秒后才生效）。 */
    private void changed(String id) {
        events.publish("biz.events", id, "biz.alert-rule.changed", Map.of("rule_id", id));
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    @Transactional
    public Map<String, Object> create(Map<String, Object> body) {
        String type = Json.text(body, "type", 24, true);
        RuleDef.parse(type, body);
        String id = Ids.next("RULE");
        jdbc.update("""
                INSERT INTO biz_alert_rule (id, org_id, version, type, name, definition, status, created_by, updated_at)
                VALUES (?, ?, 1, ?, ?, ?, 'DRAFT', ?, ?)""", id, ContextHolder.require().orgId(), type,
                Json.text(body, "name", 128, true), Sql.jsonb(definition(body)), ContextHolder.require().actorId(),
                Sql.ts(clock.instant()));
        return get(id);
    }

    /** 修改：已有草稿时修改草稿；只有已发布版本时生成新的草稿版本。审批中不能修改。 */
    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> body) {
        List<Map<String, Object>> versions = versions(id);
        if (versions.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        Map<String, Object> latest = versions.get(0);
        String type = (String) latest.get("type");
        RuleDef.parse(type, body);
        String status = (String) latest.get("status");
        if ("PENDING_APPROVAL".equals(status)) {
            throw new BasiraException(BizErrors.LOCKED);
        }
        if ("DRAFT".equals(status)) {
            int expected = Json.integer(body, "row_version", 1, Integer.MAX_VALUE, true);
            int n = jdbc.update("""
                    UPDATE biz_alert_rule SET name = ?, definition = ?, updated_at = ?, row_version = row_version + 1
                    WHERE id = ? AND version = ? AND status = 'DRAFT' AND row_version = ?""", Json.text(body, "name", 128, true),
                    Sql.jsonb(definition(body)), Sql.ts(clock.instant()), id, latest.get("version"), expected);
            if (n == 0) {
                throw new BasiraException(BizErrors.VERSION_CONFLICT);
            }
        } else {
            jdbc.update("""
                    INSERT INTO biz_alert_rule (id, org_id, version, type, name, definition, status, created_by, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 'DRAFT', ?, ?)""", id, ContextHolder.require().orgId(),
                    (Integer) latest.get("version") + 1, type, Json.text(body, "name", 128, true), Sql.jsonb(definition(body)),
                    ContextHolder.require().actorId(), Sql.ts(clock.instant()));
        }
        return get(id);
    }

    @Transactional
    public Map<String, Object> submit(String id) {
        Map<String, Object> draft = versions(id).stream().filter(v -> "DRAFT".equals(v.get("status"))).findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.STATE, Msg.of("biz.rule.no_draft")));
        int v = (Integer) draft.get("version");
        Optional<String> approval = approvals.getObject().submit(new ApprovalEngine.Submission(BIZ_TYPE, id, v,
                "告警规则：" + draft.get("name"), Map.of("version", v)));
        jdbc.update("UPDATE biz_alert_rule SET status = 'PENDING_APPROVAL', row_version = row_version + 1 WHERE id = ? AND version = ?",
                id, v);
        if (approval.isEmpty()) {
            publish(id, v);
        }
        return get(id);
    }

    @Transactional
    public Map<String, Object> setEnabled(String id, boolean enabled) {
        int n = jdbc.update("UPDATE biz_alert_rule SET status = ?, updated_at = ?, row_version = row_version + 1 WHERE id = ? AND status = ?",
                enabled ? "PUBLISHED" : "DISABLED", Sql.ts(clock.instant()), id, enabled ? "DISABLED" : "PUBLISHED");
        if (n == 0) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.rule.state"));
        }
        changed(id);
        return get(id);
    }

    @Override
    public void onApproved(Context c) {
        publish(c.bizId(), c.bizVersion());
    }

    private void publish(String id, int version) {
        jdbc.update("UPDATE biz_alert_rule SET status = 'RETIRED', row_version = row_version + 1 WHERE id = ? AND status IN ('PUBLISHED', 'DISABLED')",
                id);
        jdbc.update("UPDATE biz_alert_rule SET status = 'PUBLISHED', updated_at = ?, row_version = row_version + 1 WHERE id = ? AND version = ?",
                Sql.ts(clock.instant()), id, version);
        changed(id);
    }

    @Override
    public void onRejected(Context c) {
        jdbc.update("UPDATE biz_alert_rule SET status = 'DRAFT', row_version = row_version + 1 WHERE id = ? AND version = ? AND status = 'PENDING_APPROVAL'",
                c.bizId(), c.bizVersion());
    }

    // ---------------------------------------------------------------- 查询

    /** 本组织某类型的已发布规则。 */
    public List<Rule> published(String type) {
        return jdbc.query("SELECT id, version, org_id, type, definition::text AS d FROM biz_alert_rule WHERE status = 'PUBLISHED' AND type = ?",
                (rs, i) -> new Rule(rs.getString("id"), rs.getInt("version"), rs.getString("org_id"),
                        RuleDef.parse(rs.getString("type"), parse(rs.getString("d")))), type);
    }

    public Rule parseRow(String orgId, String id, int version, String type, String definition) {
        return new Rule(id, version, orgId, RuleDef.parse(type, parse(definition)));
    }

    public List<Map<String, Object>> list() {
        return jdbc.query("""
                SELECT DISTINCT ON (id) * FROM biz_alert_rule WHERE status <> 'RETIRED' ORDER BY id, version DESC""",
                (rs, i) -> row(rs));
    }

    public Map<String, Object> get(String id) {
        List<Map<String, Object>> v = versions(id);
        if (v.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        Map<String, Object> out = new LinkedHashMap<>(v.get(0));
        out.put("versions", v.stream().map(x -> Map.of("version", x.get("version"), "status", x.get("status"))).toList());
        return out;
    }

    private List<Map<String, Object>> versions(String id) {
        return jdbc.query("SELECT * FROM biz_alert_rule WHERE id = ? ORDER BY version DESC", (rs, i) -> row(rs), id);
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("version", rs.getInt("version"));
        m.put("type", rs.getString("type"));
        m.put("name", rs.getString("name"));
        m.put("definition", Sql.map(rs, "definition"));
        m.put("status", rs.getString("status"));
        m.put("hit_count", rs.getLong("hit_count"));
        m.put("false_positive_count", rs.getLong("false_positive_count"));
        m.put("row_version", rs.getInt("row_version"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        return m;
    }

    private static Map<String, Object> definition(Map<String, Object> body) {
        Map<String, Object> d = new LinkedHashMap<>();
        for (String k : List.of("name", "severity", "match", "conditions", "window_minutes", "threshold", "suppression_minutes",
                "sla_minutes")) {
            if (body.get(k) != null) {
                d.put(k, body.get(k));
            }
        }
        // 已由 RuleDef.parse 校验为整数；按整数保存（12.0 → 12），数据库函数 biz_risk_orgs 按整数读取
        if (body.get("risk_weight") instanceof Number n && n.intValue() > 0) {
            d.put("risk_weight", n.intValue());
        }
        return d;
    }

    private Map<String, Object> parse(String s) {
        try {
            return json.readValue(s, new TypeReference<>() { });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
