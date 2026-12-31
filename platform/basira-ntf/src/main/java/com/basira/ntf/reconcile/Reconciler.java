package com.basira.ntf.reconcile;

import com.basira.ntf.grant.BizClient;
import com.basira.ntf.grant.GrantService;
import com.basira.ntf.recipient.Directory;
import com.basira.ntf.support.OrgScope;
import com.basira.ntf.todo.TodoService;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 每天按组织与业务服务对账（《通知交付服务详细设计》3.1）：补建缺失的待办、关闭多余的待办。
 * 有差异说明事件链路有问题，记 {@code RECONCILE_DIFF} 日志（告警规则据此配置）。同时处理到期授权和过期墓碑。
 */
@Component
public class Reconciler {

    private static final Logger log = LoggerFactory.getLogger(Reconciler.class);
    /** 对账开始前这么久之内创建的待办不关闭：对应的事件可能还在路上。 */
    private static final Duration GRACE = Duration.ofMinutes(5);

    public record Result(String orgId, int openTasks, int created, int closed, String error) {
    }

    private final Directory directory;
    private final BizClient biz;
    private final TodoService todos;
    private final GrantService grants;
    private final OrgScope orgScope;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public Reconciler(Directory directory, BizClient biz, TodoService todos, GrantService grants, OrgScope orgScope,
                      JdbcTemplate jdbc, Clock clock) {
        this.directory = directory;
        this.biz = biz;
        this.todos = todos;
        this.grants = grants;
        this.orgScope = orgScope;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 多副本时只由一个实例对账（评审 R8-P10）。 */
    @Scheduled(cron = "${ntf.reconcile.cron:0 30 3 * * *}")
    public void scheduledRunAll() {
        com.basira.sdk.data.ClusterLock.runAlone(jdbc.getDataSource(), "ntf-reconcile", this::runAll);
    }

    public List<Result> runAll() {
        List<Result> out = new ArrayList<>();
        for (var org : directory.orgs()) {
            out.add(run(org.id()));
        }
        return out;
    }

    public Result run(String orgId) {
        Instant started = clock.instant();
        Result r;
        try {
            r = orgScope.call(orgId, () -> reconcile(orgId, started));
        } catch (RuntimeException e) {
            log.warn("Reconcile of {} failed", orgId, e);
            r = new Result(orgId, 0, 0, 0, e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        jdbc.update("""
                INSERT INTO ntf_reconcile_run (id, org_id, started_at, open_tasks, created, closed, error)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", Ids.next("REC"), orgId, Timestamp.from(started), r.openTasks(),
                r.created(), r.closed(), r.error());
        if (r.created() + r.closed() > 0) {
            log.warn("RECONCILE_DIFF org={} created={} closed={}", orgId, r.created(), r.closed());
        }
        return r;
    }

    private Result reconcile(String orgId, Instant started) {
        JsonNode remote = biz.openTasks(orgId);
        Map<String, TodoService.OpenTask> local = todos.openTasks();
        int created = 0;
        int closed = 0;
        Set<String> seen = new HashSet<>();
        for (JsonNode t : remote) {
            List<String> candidates = new ArrayList<>();
            t.path("candidates").forEach(c -> candidates.add(c.asText()));
            TodoService.Task task = new TodoService.Task(t.path("task_id").asText(), t.path("task_version").asInt(),
                    t.path("approval_id").asText(), t.path("biz_type").asText(""), t.path("title").asText(""),
                    candidates, t.hasNonNull("due_at") ? Instant.parse(t.path("due_at").asText()) : null);
            seen.add(task.taskId());
            TodoService.OpenTask mine = local.get(task.taskId());
            if (mine == null || mine.version() < task.version() || !mine.accounts().equals(new HashSet<>(candidates))) {
                if (mine != null && mine.version() >= task.version()) {
                    // 版本相同但候选人不同：以业务服务为准，用更高的版本号重写
                    task = new TodoService.Task(task.taskId(), mine.version() + 1, task.approvalId(), task.bizType(),
                            task.title(), task.candidates(), task.dueAt());
                }
                todos.upsert(orgId, task, true);
                created++;
            }
        }
        for (var e : local.entrySet()) {
            if (!seen.contains(e.getKey()) && e.getValue().createdAt().isBefore(started.minus(GRACE))) {
                closed += todos.voidTask(e.getKey());
            }
        }
        grants.expire();
        todos.purgeTombstones();
        return new Result(orgId, remote.size(), created, closed, null);
    }

    public List<Map<String, Object>> recent(int limit) {
        return jdbc.query("""
                SELECT id, org_id, started_at, open_tasks, created, closed, error FROM ntf_reconcile_run
                ORDER BY started_at DESC LIMIT ?""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("started_at", rs.getTimestamp("started_at").toInstant().toString());
            m.put("open_tasks", rs.getInt("open_tasks"));
            m.put("created", rs.getInt("created"));
            m.put("closed", rs.getInt("closed"));
            m.put("error", rs.getString("error"));
            return m;
        }, Math.max(1, Math.min(limit, 500)));
    }
}
