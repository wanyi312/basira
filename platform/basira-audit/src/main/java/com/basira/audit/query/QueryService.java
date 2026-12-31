package com.basira.audit.query;

import com.basira.audit.chain.AuditRecord;
import com.basira.audit.config.AuditProperties;
import com.basira.audit.domain.AuditErrors;
import com.basira.audit.support.Sql;
import com.basira.sdk.audit.AuditEvent;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/** 检索、详情、按调用链查看、统计（第 4 章）。每次调用都写一条安全级别的审计记录。 */
public class QueryService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AuditProperties.Query cfg;
    private final AccessAudit access;

    public QueryService(JdbcTemplate jdbc, TransactionTemplate tx, AuditProperties props, AccessAudit access) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.cfg = props.getQuery();
        this.access = access;
    }

    public static Scope scope() {
        Scope s = Scope.of(ContextHolder.require());
        if (s.empty()) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        return s;
    }

    public static boolean withHash(BasiraContext ctx) {
        return ctx.hasPermission(Scope.READ_PLATFORM);
    }

    public Map<String, Object> search(Map<String, Object> body) {
        Scope scope = scope();
        Criteria c = Criteria.parse(body, Duration.ofDays(cfg.getMaxDays()));
        int limit = body.get("limit") instanceof Number n ? Math.max(1, Math.min(cfg.getMaxPage(), n.intValue())) : 50;
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT * FROM au_record WHERE ").append(c.sql(args)).append(" AND ")
                .append(scope.sql(args));
        if (body.get("cursor") instanceof String cur && !cur.isBlank()) {
            Criteria.Cursor k = Criteria.Cursor.decode(cur);
            sql.append(" AND (occurred_at, chain_id, seq) < (?, ?, ?)");
            args.add(Sql.ts(k.occurredAt()));
            args.add(k.chainId());
            args.add(k.seq());
        }
        sql.append(" ORDER BY occurred_at DESC, chain_id DESC, seq DESC LIMIT ?");
        args.add(limit + 1);
        List<AuditRecord> rows = run(sql.toString(), args);
        access.record("audit.log:search", "audit_query", null, AuditEvent.Outcome.SUCCESS, null, c.toMap());
        boolean more = rows.size() > limit;
        List<AuditRecord> page = more ? rows.subList(0, limit) : rows;
        boolean hash = withHash(ContextHolder.require());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", page.stream().map(r -> r.view(hash)).toList());
        out.put("next_cursor", more ? new Criteria.Cursor(page.get(limit - 1).occurredAt(), page.get(limit - 1).chainId(),
                page.get(limit - 1).seq()).encode() : null);
        return out;
    }

    public Map<String, Object> get(String auditId) {
        Scope scope = scope();
        List<Object> args = new ArrayList<>();
        args.add(auditId);
        List<AuditRecord> rows = run("SELECT * FROM au_record WHERE audit_id = ? AND " + scope.sql(args), args);
        access.record("audit.log:view", "audit_record", auditId,
                rows.isEmpty() ? AuditEvent.Outcome.FAILURE : AuditEvent.Outcome.SUCCESS, null, null);
        if (rows.isEmpty()) {
            throw new BasiraException(AuditErrors.RECORD_NOT_FOUND);
        }
        return rows.get(0).view(withHash(ContextHolder.require()));
    }

    /** 同一调用链（trace_id）上、在查看范围内的记录，按发生时间排列。 */
    public List<Map<String, Object>> trace(String traceId) {
        Scope scope = scope();
        List<Object> args = new ArrayList<>();
        args.add(traceId);
        List<AuditRecord> rows = run("SELECT * FROM au_record WHERE trace_id = ? AND " + scope.sql(args)
                + " ORDER BY occurred_at, chain_id, seq LIMIT 500", args);
        access.record("audit.log:trace", "trace", traceId, AuditEvent.Outcome.SUCCESS, null, null);
        boolean hash = withHash(ContextHolder.require());
        return rows.stream().map(r -> r.view(hash)).toList();
    }

    /** 按级别、结果、操作汇总（4.5）。 */
    public Map<String, Object> stats(Map<String, Object> body) {
        Scope scope = scope();
        Criteria c = Criteria.parse(body, Duration.ofDays(cfg.getMaxDays()));
        List<Object> args = new ArrayList<>();
        String where = c.sql(args) + " AND " + scope.sql(args);
        Map<String, Object> out = new LinkedHashMap<>();
        tx.executeWithoutResult(s -> {
            Sql.timeout(jdbc, cfg.getTimeoutMs());
            try {
                out.put("by_level_outcome", jdbc.queryForList("SELECT level, outcome, count(*) AS n FROM au_record WHERE "
                        + where + " GROUP BY level, outcome ORDER BY level, outcome", args.toArray()));
                out.put("top_actions", jdbc.queryForList("SELECT action, count(*) AS n FROM au_record WHERE " + where
                        + " GROUP BY action ORDER BY n DESC, action LIMIT 20", args.toArray()));
                out.put("top_actors", jdbc.queryForList("SELECT actor_id, count(*) AS n FROM au_record WHERE " + where
                        + " GROUP BY actor_id ORDER BY n DESC, actor_id LIMIT 20", args.toArray()));
            } catch (RuntimeException e) {
                throw Sql.translate(e);
            }
        });
        access.record("audit.log:stats", "audit_query", null, AuditEvent.Outcome.SUCCESS, null, c.toMap());
        return out;
    }

    private List<AuditRecord> run(String sql, List<Object> args) {
        return tx.execute(s -> {
            Sql.timeout(jdbc, cfg.getTimeoutMs());
            try {
                return jdbc.query(sql, (rs, i) -> AuditRecord.row(rs), args.toArray());
            } catch (RuntimeException e) {
                throw Sql.translate(e);
            }
        });
    }
}
