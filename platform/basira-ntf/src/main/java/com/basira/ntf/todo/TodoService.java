package com.basira.ntf.todo;

import com.basira.ntf.push.Pusher;
import com.basira.ntf.recipient.Directory;
import com.basira.sdk.core.id.Ids;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 待办是审批任务的投影（《通知交付服务详细设计》第 3 章）。每个任务事件带版本号，旧版本的事件丢弃；
 * 关闭事件先于创建事件到达时记一条墓碑，之后到达的创建事件不再生成待办。所有方法在事件所属组织的上下文中执行。
 */
@Service
public class TodoService {

    private static final Logger log = LoggerFactory.getLogger(TodoService.class);
    public static final String APPROVAL_TOMBSTONE = "approval:";

    /** 一个审批任务的当前状态（来自审批事件或对账）。 */
    public record Task(String taskId, int version, String approvalId, String bizType, String title,
                       List<String> candidates, Instant dueAt) {
    }

    /** 本地一个未处理任务的投影：版本号、候选人、创建时间。 */
    public record OpenTask(int version, Set<String> accounts, Instant createdAt) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Directory directory;
    private final Pusher pusher;

    public TodoService(JdbcTemplate jdbc, Clock clock, Directory directory, Pusher pusher) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.directory = directory;
        this.pusher = pusher;
    }

    /**
     * 任务创建或转办：为候选人生成待办，不在新候选人中的原待办改为“已失效”。
     *
     * @param ignoreTombstone 对账时为 true：业务服务说任务仍未完成，以它为准
     * @return 新获得待办的账号（需要通知）
     */
    @Transactional
    public Set<String> upsert(String orgId, Task t, boolean ignoreTombstone) {
        if (!ignoreTombstone && tombstoned(t.taskId(), t.approvalId())) {
            log.info("Task {} already closed, ignoring version {}", t.taskId(), t.version());
            return Set.of();
        }
        if (ignoreTombstone) {
            jdbc.update("DELETE FROM ntf_task_tombstone WHERE task_id IN (?, ?)", t.taskId(), APPROVAL_TOMBSTONE + t.approvalId());
        }
        Integer current = jdbc.queryForObject("SELECT max(task_version) FROM ntf_todo WHERE task_id = ?", Integer.class, t.taskId());
        if (current != null && current >= t.version()) {
            return Set.of();
        }
        // 候选人由业务服务给出，这里仍然校验所在组织和账号状态
        Set<String> candidates = new LinkedHashSet<>();
        directory.byIds(t.candidates().stream().distinct().toList()).stream()
                .filter(a -> orgId.equals(a.orgId())).forEach(a -> candidates.add(a.id()));
        Map<String, String> before = new HashMap<>();
        jdbc.query("SELECT account_id, status FROM ntf_todo WHERE task_id = ?",
                rs -> {
                    before.put(rs.getString(1), rs.getString(2));
                }, t.taskId());
        Timestamp now = Timestamp.from(clock.instant());
        Timestamp due = t.dueAt() == null ? null : Timestamp.from(t.dueAt());
        Set<String> opened = new LinkedHashSet<>();
        for (String acc : candidates) {
            jdbc.update("""
                    INSERT INTO ntf_todo (id, org_id, task_id, task_version, approval_id, biz_type, title, account_id,
                                          status, due_at, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)
                    ON CONFLICT (task_id, account_id) DO UPDATE SET status = 'OPEN', done_by_me = FALSE, closed_at = NULL,
                      task_version = EXCLUDED.task_version, title = EXCLUDED.title, due_at = EXCLUDED.due_at""",
                    Ids.next("TODO"), orgId, t.taskId(), t.version(), t.approvalId(), t.bizType(), t.title(), acc, due, now);
            if (!"OPEN".equals(before.get(acc))) {
                opened.add(acc);
            }
        }
        jdbc.update("""
                UPDATE ntf_todo SET status = 'VOID', closed_at = ? WHERE task_id = ? AND status = 'OPEN'
                  AND NOT (account_id = ANY (?))""", now, t.taskId(), (Object) candidates.toArray(String[]::new));
        jdbc.update("UPDATE ntf_todo SET task_version = ? WHERE task_id = ?", t.version(), t.taskId());
        Set<String> affected = new LinkedHashSet<>(before.keySet());
        affected.addAll(candidates);
        pusher.countersAfterCommit(affected);
        return opened;
    }

    /** 任务完成：全部待办改为“已处理”，处理人的那条标记为“由我处理”。 */
    @Transactional
    public void completed(String orgId, String taskId, int version, String completedBy) {
        Integer current = jdbc.queryForObject("SELECT max(task_version) FROM ntf_todo WHERE task_id = ?", Integer.class, taskId);
        if (current == null) {
            tombstone(orgId, taskId, version);
            return;
        }
        if (current >= version) {
            return;
        }
        List<String> accounts = jdbc.queryForList("SELECT account_id FROM ntf_todo WHERE task_id = ?", String.class, taskId);
        jdbc.update("""
                UPDATE ntf_todo SET status = CASE WHEN status = 'OPEN' THEN 'DONE' ELSE status END,
                  done_by_me = (account_id = ? AND status = 'OPEN'),
                  closed_at = COALESCE(closed_at, ?), task_version = ?
                WHERE task_id = ?""", completedBy, Timestamp.from(clock.instant()), version, taskId);
        pusher.countersAfterCommit(new LinkedHashSet<>(accounts));
    }

    /** 审批结束（通过、驳回、撤回）：所有未处理的待办失效；之后到达的该审批的创建事件都忽略。 */
    @Transactional
    public void finished(String orgId, String approvalId) {
        List<String> accounts = jdbc.queryForList(
                "UPDATE ntf_todo SET status = 'VOID', closed_at = ? WHERE approval_id = ? AND status = 'OPEN' RETURNING account_id",
                String.class, Timestamp.from(clock.instant()), approvalId);
        tombstone(orgId, APPROVAL_TOMBSTONE + approvalId, Integer.MAX_VALUE);
        pusher.countersAfterCommit(new LinkedHashSet<>(accounts));
    }

    /** 对账：关闭业务服务中已不存在的任务的待办。 */
    @Transactional
    public int voidTask(String taskId) {
        List<String> accounts = jdbc.queryForList(
                "UPDATE ntf_todo SET status = 'VOID', closed_at = ? WHERE task_id = ? AND status = 'OPEN' RETURNING account_id",
                String.class, Timestamp.from(clock.instant()), taskId);
        pusher.countersAfterCommit(new LinkedHashSet<>(accounts));
        return accounts.isEmpty() ? 0 : 1;
    }

    /** 本组织所有未处理任务的投影（对账用）。 */
    public Map<String, OpenTask> openTasks() {
        Map<String, OpenTask> out = new LinkedHashMap<>();
        jdbc.query("SELECT task_id, task_version, account_id, created_at FROM ntf_todo WHERE status = 'OPEN' ORDER BY task_id",
                rs -> {
                    OpenTask prev = out.get(rs.getString(1));
                    Set<String> accs = prev == null ? new LinkedHashSet<>() : new LinkedHashSet<>(prev.accounts());
                    accs.add(rs.getString(3));
                    Instant created = rs.getTimestamp(4).toInstant();
                    out.put(rs.getString(1), new OpenTask(rs.getInt(2), accs,
                            prev == null || created.isBefore(prev.createdAt()) ? created : prev.createdAt()));
                });
        return out;
    }

    public List<Map<String, Object>> list(String accountId, String status, int limit) {
        List<Object> args = new ArrayList<>(List.of(accountId));
        String filter = "";
        if (status != null) {
            filter = " AND status = ?";
            args.add(status);
        }
        args.add(Math.max(1, Math.min(limit, 200)));
        return jdbc.query("""
                SELECT id, task_id, approval_id, biz_type, title, status, done_by_me, due_at, created_at, closed_at
                FROM ntf_todo WHERE account_id = ?""" + filter + " ORDER BY created_at DESC LIMIT ?", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("task_id", rs.getString("task_id"));
            m.put("approval_id", rs.getString("approval_id"));
            m.put("biz_type", rs.getString("biz_type"));
            m.put("title", rs.getString("title"));
            m.put("status", rs.getString("status"));
            m.put("done_by_me", rs.getBoolean("done_by_me"));
            m.put("due_at", iso(rs.getTimestamp("due_at")));
            m.put("created_at", iso(rs.getTimestamp("created_at")));
            m.put("closed_at", iso(rs.getTimestamp("closed_at")));
            return m;
        }, args.toArray());
    }

    /** 删除 7 天前的墓碑。 */
    @Transactional
    public int purgeTombstones() {
        return jdbc.update("DELETE FROM ntf_task_tombstone WHERE created_at < ?",
                Timestamp.from(clock.instant().minus(java.time.Duration.ofDays(7))));
    }

    private boolean tombstoned(String taskId, String approvalId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM ntf_task_tombstone WHERE task_id IN (?, ?))", Boolean.class,
                taskId, APPROVAL_TOMBSTONE + approvalId));
    }

    private void tombstone(String orgId, String key, int version) {
        jdbc.update("""
                INSERT INTO ntf_task_tombstone (task_id, org_id, task_version, created_at) VALUES (?, ?, ?, ?)
                ON CONFLICT (task_id) DO UPDATE SET task_version = GREATEST(ntf_task_tombstone.task_version, EXCLUDED.task_version)""",
                key, orgId, version, Timestamp.from(clock.instant()));
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }
}
