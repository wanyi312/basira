package com.basira.model.org;

import com.basira.model.domain.ModelErrors;
import com.basira.model.job.JobService;
import com.basira.model.support.OrgScope;
import com.basira.model.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.event.EventPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 组织外部处理开关（4.2、第 8 章）：组织管理员为本组织申请或关闭；平台安全管理员批准或拒绝。
 * 申请、批准、拒绝、关闭都记录在本服务的日志表并发出事件（审计由接口上的 @Audited 记录）。关闭立即生效：
 * 路由每次派发都重新读取开关。
 */
public class OrgExternalService {

    public static final String REQUEST = "me.org-external:request";
    public static final String APPROVE = "me.org-external:approve";
    private static final Pattern ORG = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final EventPublisher events;
    private final Clock clock;

    public OrgExternalService(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, EventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.events = events;
        this.clock = clock;
    }

    /** 组织管理员看本组织的状态和记录；平台安全管理员看全部申请。 */
    public Map<String, Object> view() {
        BasiraContext ctx = ContextHolder.require();
        if (Orgs.PLATFORM.equals(ctx.orgId()) && ctx.hasPermission(APPROVE)) {
            List<Map<String, Object>> all = tx.execute(s -> jdbc.query("SELECT * FROM me_org_external_all()", (rs, i) -> row(rs)));
            return Map.of("requests", all);
        }
        if (!ctx.hasPermission(REQUEST) || Orgs.PLATFORM.equals(ctx.orgId()) || Orgs.PUBLIC.equals(ctx.orgId())) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        return tx.execute(s -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("org_id", ctx.orgId());
            m.put("current", jdbc.query("SELECT * FROM me_org_external WHERE org_id = ?", (rs, i) -> row(rs), ctx.orgId())
                    .stream().findFirst().orElse(null));
            m.put("log", jdbc.queryForList("""
                    SELECT action, actor, note, at FROM me_org_external_log WHERE org_id = ? ORDER BY id DESC LIMIT 100""",
                    ctx.orgId()).stream().map(r -> {
                        Map<String, Object> e = new LinkedHashMap<>(r);
                        e.put("at", ((java.sql.Timestamp) r.get("at")).toInstant().toString());
                        return e;
                    }).toList());
            return m;
        });
    }

    public Map<String, Object> request(Map<String, Object> body) {
        BasiraContext ctx = memberOrg();
        String reason = text(body, "reason");
        return tx.execute(s -> {
            Instant now = clock.instant();
            Map<String, Object> cur = current(ctx.orgId());
            if (cur != null && ("REQUESTED".equals(cur.get("status")) || "APPROVED".equals(cur.get("status")))) {
                throw new BasiraException(ModelErrors.STATE, Msg.of("me.org_external.state", cur.get("status")));
            }
            jdbc.update("""
                    INSERT INTO me_org_external (org_id, status, reason, requested_by, requested_at)
                    VALUES (?, 'REQUESTED', ?, ?, ?)
                    ON CONFLICT (org_id) DO UPDATE SET status = 'REQUESTED', reason = excluded.reason,
                      requested_by = excluded.requested_by, requested_at = excluded.requested_at, decided_by = NULL,
                      decided_at = NULL, comment = NULL, version = me_org_external.version + 1""",
                    ctx.orgId(), reason, ctx.actorId(), Sql.ts(now));
            log(ctx.orgId(), "REQUEST", ctx.actorId(), reason, now);
            events.publish(JobService.TOPIC, ctx.orgId(), "me.org-external.requested",
                    Map.of("org_id", ctx.orgId(), "requested_by", ctx.actorId()));
            return current(ctx.orgId());
        });
    }

    public Map<String, Object> disable(Map<String, Object> body) {
        BasiraContext ctx = memberOrg();
        String note = body.get("reason") instanceof String r ? cut(r, 1000) : null;
        return tx.execute(s -> {
            Instant now = clock.instant();
            Map<String, Object> cur = current(ctx.orgId());
            if (cur == null || "DISABLED".equals(cur.get("status"))) {
                return cur == null ? Map.of("org_id", ctx.orgId(), "status", "DISABLED") : cur;
            }
            jdbc.update("""
                    UPDATE me_org_external SET status = 'DISABLED', decided_by = ?, decided_at = ?, comment = ?,
                      version = version + 1 WHERE org_id = ?""", ctx.actorId(), Sql.ts(now), note, ctx.orgId());
            log(ctx.orgId(), "DISABLE", ctx.actorId(), note, now);
            events.publish(JobService.TOPIC, ctx.orgId(), "me.org-external.changed",
                    Map.of("org_id", ctx.orgId(), "status", "DISABLED"));
            return current(ctx.orgId());
        });
    }

    /** 平台安全管理员批准或拒绝。写入目标组织的数据时切换到该组织的上下文（新事务、新连接）。 */
    public Map<String, Object> decide(String orgId, boolean approve, Map<String, Object> body) {
        BasiraContext ctx = ContextHolder.require();
        if (!Orgs.PLATFORM.equals(ctx.orgId()) || !ctx.hasPermission(APPROVE)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        if (orgId == null || !ORG.matcher(orgId).matches() || Orgs.PLATFORM.equals(orgId) || Orgs.PUBLIC.equals(orgId)) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", "org_id"));
        }
        String comment = text(body, "comment");
        String actor = ctx.actorId();
        // 接口外层（审计）已开启事务、连接属于平台组织：在目标组织的上下文中另开新事务，取得新连接
        TransactionTemplate fresh = new TransactionTemplate(tx.getTransactionManager());
        fresh.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);
        return orgScope.call(orgId, () -> fresh.execute(s -> {
            Instant now = clock.instant();
            Map<String, Object> cur = current(orgId);
            if (cur == null || !"REQUESTED".equals(cur.get("status"))) {
                throw new BasiraException(ModelErrors.STATE, Msg.of("me.org_external.state",
                        cur == null ? "NONE" : cur.get("status")));
            }
            String status = approve ? "APPROVED" : "REJECTED";
            jdbc.update("""
                    UPDATE me_org_external SET status = ?, decided_by = ?, decided_at = ?, comment = ?, version = version + 1
                    WHERE org_id = ?""", status, actor, Sql.ts(now), comment, orgId);
            log(orgId, approve ? "APPROVE" : "REJECT", actor, comment, now);
            events.publish(JobService.TOPIC, orgId, "me.org-external.changed", Map.of("org_id", orgId, "status", status));
            return current(orgId);
        }));
    }

    private Map<String, Object> current(String orgId) {
        return jdbc.query("SELECT * FROM me_org_external WHERE org_id = ?", (rs, i) -> row(rs), orgId).stream().findFirst()
                .orElse(null);
    }

    private void log(String orgId, String action, String actor, String note, Instant at) {
        jdbc.update("INSERT INTO me_org_external_log (org_id, action, actor, note, at) VALUES (?, ?, ?, ?, ?)",
                orgId, action, actor, note, Sql.ts(at));
    }

    private static BasiraContext memberOrg() {
        BasiraContext ctx = ContextHolder.require();
        if (Orgs.PLATFORM.equals(ctx.orgId()) || Orgs.PUBLIC.equals(ctx.orgId())) {
            throw new BasiraException(ModelErrors.ORG_NOT_ALLOWED);
        }
        return ctx;
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("org_id", rs.getString("org_id"));
        m.put("status", rs.getString("status"));
        m.put("reason", rs.getString("reason"));
        m.put("requested_by", rs.getString("requested_by"));
        m.put("requested_at", Sql.iso(rs, "requested_at"));
        m.put("decided_by", rs.getString("decided_by"));
        m.put("decided_at", Sql.iso(rs, "decided_at"));
        m.put("comment", rs.getString("comment"));
        m.put("version", rs.getInt("version"));
        return m;
    }

    private static String text(Map<String, Object> body, String key) {
        if (!(body.get(key) instanceof String s) || s.isBlank() || s.length() > 1000) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", key));
        }
        return s.strip();
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
