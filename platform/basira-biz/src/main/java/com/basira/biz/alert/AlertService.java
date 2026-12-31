package com.basira.biz.alert;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.config.BizProperties;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.crypto.Digests;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 告警的生成、去重与处置（4.4、4.5）。
 * <ul>
 *   <li>指纹 = 规则 + 主体。同一指纹在抑制时间内再次命中：告警未关闭时追加命中记录，已关闭时忽略。</li>
 *   <li>状态机见 4.5；每次变化都要填写原因并记录历史。{@code critical} 告警只有审核员能关闭或判定误报。</li>
 *   <li>升级、关闭是否走审批由组织的流程配置决定（默认不走）；走审批时告警在审批期间锁定。</li>
 * </ul>
 */
public class AlertService implements ApprovalHandler {

    public static final String HANDLE = "biz.alert:handle";
    public static final String CLOSE_CRITICAL = "biz.alert:close-critical";
    public static final String TOPIC = "biz.events";

    /** 动作 → (允许的起始状态, 目标状态) */
    private static final Map<String, Object[]> ACTIONS = Map.of(
            "acknowledge", new Object[] {Set.of("NEW"), "ACKNOWLEDGED"},
            "investigate", new Object[] {Set.of("ACKNOWLEDGED", "REOPENED", "ESCALATED"), "INVESTIGATING"},
            "confirm", new Object[] {Set.of("INVESTIGATING"), "CONFIRMED"},
            "false_positive", new Object[] {Set.of("INVESTIGATING"), "FALSE_POSITIVE"},
            "escalate", new Object[] {Set.of("NEW", "ACKNOWLEDGED", "INVESTIGATING"), "ESCALATED"},
            "close", new Object[] {Set.of("NEW", "CONFIRMED", "FALSE_POSITIVE"), "CLOSED"},
            "reopen", new Object[] {Set.of("CLOSED"), "REOPENED"});

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final ObjectProvider<ApprovalEngine> approvals;
    private final BizProperties props;
    private final Clock clock;

    public AlertService(JdbcTemplate jdbc, EventPublisher events, ObjectProvider<ApprovalEngine> approvals, BizProperties props,
                        Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.approvals = approvals;
        this.props = props;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 生成

    /**
     * 规则命中（在当前组织、当前事务中）。
     * @param subjectKey 告警主体（如 {@code asset:AST-1}、{@code track:abc123}、{@code relation:REL-1}）
     * @return 新建或追加命中的告警 ID；在抑制期内被忽略时为空
     */
    public Optional<String> hit(AlertRuleService.Rule rule, String subjectKey, Map<String, Object> subject, String title,
                                Map<String, Object> evidence, Instant at) {
        String fp = Digests.sha256Hex(rule.id() + "|" + subjectKey);
        // 同一指纹的命中串行处理（第 2 批实测第 29 项，R6-P08）：原来还没有告警时两条并发命中都查不到已有告警，
        // 各建一条；事务级咨询锁在提交或回滚时释放
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", Object.class, "biz_alert:" + fp);
        Duration suppression = Duration.ofMinutes(rule.def().suppressionMinutes());
        List<Map<String, Object>> prev = jdbc.queryForList("""
                SELECT id, status, last_hit_at, closed_at FROM biz_alert WHERE fingerprint = ? ORDER BY last_hit_at DESC LIMIT 1 FOR UPDATE""",
                fp);
        Instant now = clock.instant();
        if (!prev.isEmpty()) {
            Map<String, Object> p = prev.get(0);
            String id = (String) p.get("id");
            // 已证实、已判误报的告警处置已有结论：再次命中要新建告警并通知，不能被静默吸收（评审 Z57）。
            // 新告警之后的命中照常在抑制窗口内并入新告警。
            String status = (String) p.get("status");
            boolean concluded = Set.of("CONFIRMED", "FALSE_POSITIVE").contains(status);
            if (!concluded && !"CLOSED".equals(status)) {
                Instant last = ((java.sql.Timestamp) p.get("last_hit_at")).toInstant();
                if (!last.isBefore(at.minus(suppression)) || suppression.isZero()) {
                    addHit(id, at, evidence);
                    jdbc.update("UPDATE biz_alert SET hit_count = hit_count + 1, last_hit_at = greatest(last_hit_at, ?) WHERE id = ?",
                            Sql.ts(at), id);
                    return Optional.of(id);
                }
            } else if (!concluded && p.get("closed_at") != null
                    && ((java.sql.Timestamp) p.get("closed_at")).toInstant().isAfter(at.minus(suppression))) {
                return Optional.empty();
            }
        }
        String id = Ids.next("ALT");
        String severity = rule.def().severity();
        Integer sla = rule.def().slaMinutes() != null ? rule.def().slaMinutes() : props.getSlaMinutes().get(severity);
        jdbc.update("""
                INSERT INTO biz_alert (id, org_id, rule_id, rule_version, fingerprint, severity, status, title, subject, sla_due_at,
                  sla_stage, sla_next_at, first_hit_at, last_hit_at) VALUES (?, ?, ?, ?, ?, ?, 'NEW', ?, ?, ?, 'ACK', ?, ?, ?)""",
                id, ContextHolder.require().orgId(),
                rule.id(), rule.version(), fp, severity, cut(title, 500), Sql.jsonb(subject),
                sla == null ? null : Sql.ts(now.plus(Duration.ofMinutes(sla))),
                sla == null ? null : Sql.ts(now.plus(Duration.ofMinutes(sla))), Sql.ts(at), Sql.ts(at));
        addHit(id, at, evidence);
        jdbc.update("UPDATE biz_alert_rule SET hit_count = hit_count + 1 WHERE id = ? AND version = ?", rule.id(), rule.version());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("alert_id", id);
        d.put("title", cut(title, 500));
        d.put("level", severity);
        d.put("rule_id", rule.id());
        events.publish(TOPIC, id, "biz.alert.created", d);
        return Optional.of(id);
    }

    private void addHit(String alertId, Instant at, Map<String, Object> evidence) {
        jdbc.update("INSERT INTO biz_alert_hit (id, org_id, alert_id, hit_at, evidence) VALUES (?, ?, ?, ?, ?)", Ids.next("AHT"),
                ContextHolder.require().orgId(), alertId, Sql.ts(at), Sql.jsonb(evidence));
    }

    // ---------------------------------------------------------------- 处置

    @Transactional
    public Map<String, Object> transition(String id, String action, Map<String, Object> body) {
        BasiraContext ctx = ContextHolder.require();
        Object[] rule = ACTIONS.get(action);
        if (rule == null) {
            throw Json.bad("action");
        }
        String reason = Json.text(body, "reason", 2000, true);
        Map<String, Object> a = lock(id);
        if (a.get("pending_approval") != null) {
            throw new BasiraException(BizErrors.LOCKED);
        }
        String from = (String) a.get("status");
        @SuppressWarnings("unchecked")
        Set<String> allowed = (Set<String>) rule[0];
        if (!allowed.contains(from)) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.alert.state", from, action));
        }
        if (body.get("expected_version") != null && Json.expectedVersion(body) != ((Number) a.get("version")).intValue()) {
            throw new BasiraException(BizErrors.VERSION_CONFLICT);
        }
        boolean critical = "critical".equals(a.get("severity"));
        boolean needsReviewer = (critical && (action.equals("close") || action.equals("false_positive")))
                || (action.equals("investigate") && "ESCALATED".equals(from));
        if (needsReviewer && !ctx.hasPermission(CLOSE_CRITICAL)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        String to = (String) rule[1];
        String escalateTo = action.equals("escalate") ? escalationTarget(ctx.orgId(), body) : null;
        if (action.equals("escalate") || action.equals("close")) {
            String bizType = action.equals("escalate") ? "alert_escalate" : "alert_close";
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("to", to);
            payload.put("reason", reason);
            if (escalateTo != null) {
                payload.put("escalate_to", escalateTo);
            }
            Optional<String> approval = approvals.getObject().submit(new ApprovalEngine.Submission(bizType, id,
                    ((Number) a.get("version")).intValue(), (action.equals("escalate") ? "告警升级：" : "告警关闭：") + a.get("title"),
                    payload));
            if (approval.isPresent()) {
                jdbc.update("UPDATE biz_alert SET pending_approval = ?, version = version + 1 WHERE id = ?", approval.get(), id);
                return get(id);
            }
        }
        // 认领、接手升级（审核员开始调查）、重新打开后开始调查：记为处理人
        boolean assign = action.equals("acknowledge")
                || (action.equals("investigate") && (!"ACKNOWLEDGED".equals(from) || a.get("assignee_id") == null));
        apply(id, from, to, ctx.actorId(), reason, assign, escalateTo);
        return get(id);
    }

    /**
     * 升级对象（评审 Z51）：{@code escalate_to} 为角色代码（默认 REVIEWER）或账号 ID。接手升级的告警需要
     * {@link #CLOSE_CRITICAL}，所以升级对象必须持有该权限：角色要至少有一名这样的持有人，账号必须是这样的持有人。
     */
    private String escalationTarget(String org, Map<String, Object> body) {
        String target = Json.text(body, "escalate_to", 64, false);
        target = target == null ? "REVIEWER" : target;
        if (directory == null) {
            return target;
        }
        List<String> perm = List.of(CLOSE_CRITICAL);
        if (target.startsWith("ACC-")) {
            String acc = target;
            boolean ok = ESCALATION_ROLES.stream().anyMatch(r -> directory.withRole(org, r, perm).stream().anyMatch(x -> x.id().equals(acc)));
            if (!ok) {
                throw Json.bad("escalate_to");
            }
            return target;
        }
        if (!ESCALATION_ROLES.contains(target) || directory.withRole(org, target, perm).isEmpty()) {
            throw Json.bad("escalate_to");
        }
        return target;
    }

    private static final List<String> ESCALATION_ROLES = List.of("REVIEWER", "ORG_ADMIN");

    private com.basira.biz.client.Directory directory;

    public AlertService directory(com.basira.biz.client.Directory d) {
        this.directory = d;
        return this;
    }

    /** 各状态的时限（评审 Z52 系统内部分）：等待认领、等待处置、等待升级对象接手；已有结论或已关闭的不计时。 */
    private Object[] deadline(String from, String to, String severity, Map<String, Object> before, Instant now) {
        Integer ack = props.getSlaMinutes().get(severity);
        Integer handle = props.getHandleMinutes().get(severity);
        return switch (to) {
            case "REOPENED" -> new Object[] {"ACK", ack == null ? null : now.plus(Duration.ofMinutes(ack))};
            case "ESCALATED" -> new Object[] {"ESCALATED", ack == null ? null : now.plus(Duration.ofMinutes(ack))};
            case "ACKNOWLEDGED" -> new Object[] {"HANDLE", handle == null ? null : now.plus(Duration.ofMinutes(handle))};
            case "INVESTIGATING" -> "ACKNOWLEDGED".equals(from) && "HANDLE".equals(before.get("sla_stage"))
                    ? null   // 认领后开始调查：沿用认领时的处置时限
                    : new Object[] {"HANDLE", handle == null ? null : now.plus(Duration.ofMinutes(handle))};
            default -> new Object[] {null, null};
        };
    }

    private void apply(String id, String from, String to, String actor, String reason, boolean assign, String escalateTo) {
        Instant now = clock.instant();
        Map<String, Object> before = lock(id);
        jdbc.update("""
                UPDATE biz_alert SET status = ?, assignee_id = CASE WHEN ? THEN ? ELSE assignee_id END,
                  closed_at = CASE WHEN ? = 'CLOSED' THEN ? ELSE closed_at END, pending_approval = NULL, version = version + 1,
                  escalated_to = CASE WHEN ? = 'ESCALATED' THEN ? ELSE escalated_to END
                WHERE id = ?""", to, assign, actor, to, Sql.ts(now), to, escalateTo, id);
        Object[] dl = deadline(from, to, (String) before.get("severity"), before, now);
        if (dl != null) {
            jdbc.update("""
                    UPDATE biz_alert SET sla_stage = ?, sla_due_at = ?, sla_next_at = ?, sla_reminders = 0, sla_notified = false
                    WHERE id = ?""", dl[0], dl[1] == null ? null : Sql.ts((Instant) dl[1]), dl[1] == null ? null : Sql.ts((Instant) dl[1]), id);
        }
        jdbc.update("""
                INSERT INTO biz_alert_event (id, org_id, alert_id, from_status, to_status, actor_id, reason, at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", Ids.next("AEV"), ContextHolder.require().orgId(), id, from, to, actor, reason,
                Sql.ts(now));
        if ("FALSE_POSITIVE".equals(to)) {
            jdbc.update("""
                    UPDATE biz_alert_rule r SET false_positive_count = false_positive_count + 1
                    FROM biz_alert a WHERE a.id = ? AND r.id = a.rule_id AND r.version = a.rule_version""", id);
        }
        Map<String, Object> a = lock(id);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("alert_id", id);
        d.put("title", a.get("title"));
        d.put("from", from);
        d.put("to", to);
        d.put("assignee_id", a.get("assignee_id"));
        d.put("previous_assignee_id", before.get("assignee_id"));
        d.put("actor_id", actor);
        d.put("level", a.get("severity"));
        d.put("escalated_to", a.get("escalated_to"));
        d.put("sla_stage", a.get("sla_stage"));
        d.put("sla_due_at", a.get("sla_due_at") == null ? null : ((java.sql.Timestamp) a.get("sla_due_at")).toInstant().toString());
        events.publish(TOPIC, id, "biz.alert.status-changed", d);
    }

    @Override
    public String bizType() {
        return "alert_escalate";
    }

    /** 升级、关闭审批通过：按申请时的目标状态执行（状态已被改变时不执行）。 */
    @Override
    public void onApproved(Context c) {
        Map<String, Object> a = lock(c.bizId());
        String to = (String) c.payload().get("to");
        jdbc.update("UPDATE biz_alert SET pending_approval = NULL WHERE id = ?", c.bizId());
        String action = to.equals("ESCALATED") ? "escalate" : "close";
        @SuppressWarnings("unchecked")
        Set<String> allowed = (Set<String>) ACTIONS.get(action)[0];
        if (allowed.contains((String) a.get("status"))) {
            apply(c.bizId(), (String) a.get("status"), to, c.submitterId(), (String) c.payload().get("reason"), false,
                    to.equals("ESCALATED") ? (String) c.payload().getOrDefault("escalate_to", "REVIEWER") : null);
        }
    }

    @Override
    public void onRejected(Context c) {
        jdbc.update("UPDATE biz_alert SET pending_approval = NULL, version = version + 1 WHERE id = ?", c.bizId());
    }

    /** 同一处理器也负责告警关闭的审批。 */
    public ApprovalHandler closeHandler() {
        AlertService self = this;
        return new ApprovalHandler() {
            @Override
            public String bizType() {
                return "alert_close";
            }

            @Override
            public void onApproved(Context c) {
                self.onApproved(c);
            }

            @Override
            public void onRejected(Context c) {
                self.onRejected(c);
            }
        };
    }

    /**
     * 时限到期未处理（调用方以告警所属组织的上下文、在事务中执行）。按状态的时限阶段提醒，之后按认领时限的间隔
     * 重复提醒，最多 {@code biz.sla-reminders} 次（评审 Z52 系统内部分）。
     */
    public void slaBreached(String id) {
        Map<String, Object> a = lock(id);
        Object next = a.get("sla_next_at");
        if (next == null || ((java.sql.Timestamp) next).toInstant().isAfter(clock.instant())
                || !Set.of("NEW", "REOPENED", "ACKNOWLEDGED", "INVESTIGATING", "ESCALATED").contains((String) a.get("status"))) {
            return;
        }
        int n = ((Number) a.get("sla_reminders")).intValue() + 1;
        Integer every = props.getSlaMinutes().get((String) a.get("severity"));
        Instant again = n < props.getSlaReminders() && every != null ? clock.instant().plus(Duration.ofMinutes(Math.max(every, 5))) : null;
        jdbc.update("UPDATE biz_alert SET sla_notified = true, sla_reminders = ?, sla_next_at = ? WHERE id = ?",
                n, again == null ? null : Sql.ts(again), id);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("alert_id", id);
        d.put("title", a.get("title"));
        d.put("assignee_id", a.get("assignee_id"));
        d.put("level", a.get("severity"));
        d.put("status", a.get("status"));
        d.put("stage", a.get("sla_stage"));
        d.put("escalated_to", a.get("escalated_to"));
        d.put("reminder", n);
        d.put("final", again == null);
        events.publish(TOPIC, id + ":sla:" + a.get("sla_stage") + ":" + n, "biz.alert.sla-breached", d);
    }

    // ---------------------------------------------------------------- 查询

    private Map<String, Object> lock(String id) {
        List<Map<String, Object>> l = jdbc.queryForList("SELECT * FROM biz_alert WHERE id = ? FOR UPDATE", id);
        if (l.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        return l.get(0);
    }

    public List<Map<String, Object>> list(String status, String severity, int limit) {
        return list(status, severity, null, limit);
    }

    /** @param assetId 只列出针对这份素材的告警（音频分析台、文档情报中心的“风险与告警”） */
    public List<Map<String, Object>> list(String status, String severity, String assetId, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM biz_alert WHERE true");
        List<Object> args = new java.util.ArrayList<>();
        if (assetId != null) {
            sql.append(" AND subject->>'type' = 'asset' AND subject->>'id' = ?");
            args.add(assetId);
        }
        if (status != null) {
            sql.append(" AND status = ?");
            args.add(status);
        }
        if (severity != null) {
            sql.append(" AND severity = ?");
            args.add(severity);
        }
        sql.append(" ORDER BY last_hit_at DESC LIMIT ?");
        args.add(Math.max(1, Math.min(200, limit)));
        return jdbc.query(sql.toString(), (rs, i) -> row(rs), args.toArray());
    }

    public Map<String, Object> get(String id) {
        List<Map<String, Object>> l = jdbc.query("SELECT * FROM biz_alert WHERE id = ?", (rs, i) -> row(rs), id);
        if (l.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        Map<String, Object> m = l.get(0);
        m.put("hits", jdbc.query("SELECT hit_at, evidence FROM biz_alert_hit WHERE alert_id = ? ORDER BY hit_at DESC LIMIT 100",
                (rs, i) -> Map.of("hit_at", Sql.iso(rs, "hit_at"), "evidence", Sql.map(rs, "evidence")), id));
        m.put("history", jdbc.query("SELECT * FROM biz_alert_event WHERE alert_id = ? ORDER BY at, id", (rs, i) -> {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("from", rs.getString("from_status"));
            e.put("to", rs.getString("to_status"));
            e.put("actor_id", rs.getString("actor_id"));
            e.put("reason", rs.getString("reason"));
            e.put("at", Sql.iso(rs, "at"));
            return e;
        }, id));
        return m;
    }

    /**
     * 态势总览的告警流：未结束（未关闭、未判为误报）的告警，严重程度高的在前、同级按最近命中排在前；带规则名称和最近一次命中的证据
     * （航迹告警的证据有位置、高度、速度，用于在地图上标出）。
     */
    public List<Map<String, Object>> feed(int limit) {
        return jdbc.query("""
                SELECT a.*, r.name AS rule_name, r.type AS rule_type, h.evidence AS last_evidence
                FROM biz_alert a
                LEFT JOIN biz_alert_rule r ON r.id = a.rule_id AND r.version = a.rule_version
                LEFT JOIN LATERAL (SELECT evidence FROM biz_alert_hit WHERE alert_id = a.id ORDER BY hit_at DESC LIMIT 1) h ON true
                WHERE a.status NOT IN ('CLOSED', 'FALSE_POSITIVE')
                ORDER BY CASE a.severity WHEN 'critical' THEN 0 WHEN 'high' THEN 1 WHEN 'medium' THEN 2 ELSE 3 END, a.last_hit_at DESC
                LIMIT ?""", (rs, i) -> {
            Map<String, Object> m = row(rs);
            m.put("rule_name", rs.getString("rule_name"));
            m.put("rule_type", rs.getString("rule_type"));
            Map<String, Object> ev = rs.getString("last_evidence") == null ? Map.of() : Sql.map(rs, "last_evidence");
            m.put("last_evidence", ev);
            if (ev.get("lat") instanceof Number lat && ev.get("lng") instanceof Number lng) {
                Map<String, Object> pos = new LinkedHashMap<>();
                pos.put("lat", lat.doubleValue());
                pos.put("lng", lng.doubleValue());
                pos.put("ts", ev.get("ts"));
                pos.put("altitude_ft", ev.get("altitude_ft"));
                pos.put("speed_kt", ev.get("speed_kt"));
                m.put("position", pos);
            }
            return m;
        }, Math.max(1, Math.min(500, limit)));
    }

    /** 态势总览：未结束的告警按级别计数，口径与告警流 {@link #feed} 相同（不含已关闭、已判为误报的）。 */
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        jdbc.query("SELECT severity, count(*) FROM biz_alert WHERE status NOT IN ('CLOSED', 'FALSE_POSITIVE') GROUP BY severity",
                rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                });
        return out;
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("rule_id", rs.getString("rule_id"));
        m.put("rule_version", rs.getInt("rule_version"));
        m.put("severity", rs.getString("severity"));
        m.put("status", rs.getString("status"));
        m.put("title", rs.getString("title"));
        m.put("subject", Sql.map(rs, "subject"));
        m.put("hit_count", rs.getInt("hit_count"));
        m.put("assignee_id", rs.getString("assignee_id"));
        m.put("sla_due_at", Sql.iso(rs, "sla_due_at"));
        m.put("sla_stage", rs.getString("sla_stage"));
        m.put("escalated_to", rs.getString("escalated_to"));
        m.put("first_hit_at", Sql.iso(rs, "first_hit_at"));
        m.put("last_hit_at", Sql.iso(rs, "last_hit_at"));
        m.put("closed_at", Sql.iso(rs, "closed_at"));
        m.put("pending_approval", rs.getString("pending_approval"));
        m.put("version", rs.getInt("version"));
        return m;
    }

    private static String cut(String s, int n) {
        return s == null ? "" : s.length() <= n ? s : s.substring(0, n);
    }
}
