package com.basira.biz.outbound;

import com.basira.biz.client.DataClient;
import com.basira.biz.support.OrgScope;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 对其他服务的异步调用（5.2、7.5）：审批通过等业务事务中只登记任务，提交后由后台执行；失败按 10 秒、20 秒……（最长 10 分钟）重试，
 * 直到成功。对方明确拒绝（4xx，版本冲突除外）时标记失败，不再重试，由业务方处理。
 * 每个任务以确定的幂等键调用对方，重复执行不会重复生效。
 */
public class Outbound {

    /** 一类异步调用。{@link #execute} 在任务所属组织的上下文中、事务之外执行；{@link #done}、{@link #failed} 在事务中执行。 */
    public interface Task {
        String kind();

        void execute(String jobId, Map<String, Object> payload);

        default void done(String jobId, Map<String, Object> payload) {
        }

        default void failed(String jobId, Map<String, Object> payload, String error) {
        }
    }

    /** 一个审批的后台动作全部完成或有失败时回调（评审 Z26），在任务状态更新的同一事务中调用。 */
    public interface EffectListener {
        void settled(String approvalId);
    }

    private static final Logger log = LoggerFactory.getLogger(Outbound.class);
    /** 审批回调执行期间登记的任务与该审批关联（见 {@link #forApproval}）。 */
    private static final ThreadLocal<String> APPROVAL = new ThreadLocal<>();
    private static final Duration LEASE = Duration.ofMinutes(5);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final ObjectMapper json;
    private final Clock clock;
    private final Map<String, Task> tasks = new HashMap<>();
    private EffectListener effects;

    public Outbound(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.json = json;
        this.clock = clock;
    }

    public void register(Task t) {
        tasks.put(t.kind(), t);
    }

    public void setEffectListener(EffectListener effects) {
        this.effects = effects;
    }

    /** 执行审批通过的回调：其间登记的任务记为该审批的执行动作，审批的执行状态置为 PENDING。 */
    public static void forApproval(String approvalId, Runnable action) {
        String before = APPROVAL.get();
        APPROVAL.set(approvalId);
        try {
            action.run();
        } finally {
            if (before == null) {
                APPROVAL.remove();
            } else {
                APPROVAL.set(before);
            }
        }
    }

    /** 在当前事务、当前组织中登记。 */
    public String enqueue(String kind, String refId, Map<String, Object> payload) {
        if (!tasks.containsKey(kind)) {
            throw new IllegalArgumentException("Unknown outbound kind " + kind);
        }
        String id = Ids.next("OUT");
        Instant now = clock.instant();
        // 审批回调之外登记、但载荷带审批单号的（如签发后的提升）也关联到该审批
        String approvalId = APPROVAL.get() != null ? APPROVAL.get()
                : payload.get("approval_id") instanceof String a && !a.isBlank() && a.length() <= 40 ? a : null;
        jdbc.update("""
                INSERT INTO biz_outbound (id, org_id, kind, ref_id, payload, status, next_attempt_at, created_at, approval_id)
                VALUES (?, ?, ?, ?, ?, 'PENDING', ?, ?, ?)""", id, ContextHolder.require().orgId(), kind, refId, Sql.jsonb(payload),
                Sql.ts(now), Sql.ts(now), approvalId);
        if (approvalId != null) {
            jdbc.update("UPDATE biz_approval SET effect_status = 'PENDING', effect_error = NULL, effect_updated_at = ? WHERE id = ?",
                    Sql.ts(now), approvalId);
        }
        return id;
    }

    /** 执行到期的任务，返回执行数。 */
    public int runDue(int max) {
        List<Map<String, Object>> due = jdbc.queryForList("SELECT id, org_id FROM biz_due_outbound(?, ?)", Sql.ts(clock.instant()), max);
        int n = 0;
        for (Map<String, Object> d : due) {
            String id = (String) d.get("id");
            if (orgScope.call((String) d.get("org_id"), () -> runOne(id))) {
                n++;
            }
        }
        return n;
    }

    private boolean runOne(String id) {
        Map<String, Object> job = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT kind, payload::text AS payload, attempts, approval_id FROM biz_outbound
                    WHERE id = ? AND status = 'PENDING' AND next_attempt_at <= ? FOR UPDATE SKIP LOCKED""", id, Sql.ts(clock.instant()));
            if (rows.isEmpty()) {
                return null;
            }
            jdbc.update("UPDATE biz_outbound SET attempts = attempts + 1, next_attempt_at = ? WHERE id = ?",
                    Sql.ts(clock.instant().plus(LEASE)), id);
            return rows.get(0);
        });
        if (job == null) {
            return false;
        }
        Task t = tasks.get((String) job.get("kind"));
        Map<String, Object> payload;
        try {
            payload = json.readValue((String) job.get("payload"), new TypeReference<>() { });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        int attempts = ((Number) job.get("attempts")).intValue() + 1;
        String approvalId = (String) job.get("approval_id");
        try {
            t.execute(id, payload);
            tx.executeWithoutResult(s -> {
                jdbc.update("UPDATE biz_outbound SET status = 'DONE', done_at = ?, last_error = NULL WHERE id = ?",
                        Sql.ts(clock.instant()), id);
                t.done(id, payload);
                settled(approvalId);
            });
        } catch (DataClient.Rejected e) {
            // 版本冲突重试：强度写回等任务每次重新读取版本，重试有意义。审批的动作带着审批时的版本，
            // 数据服务已经放过了印证、证据这类不改变内容的变化，仍然冲突说明内容变了，重试不会成功（评审 Z26）
            if (e.status() == 409 && attempts < 5 && approvalId == null) {
                retry(id, attempts, e.toString());
            } else {
                log.warn("Outbound {} {} rejected: {}", t.kind(), id, e.getMessage());
                tx.executeWithoutResult(s -> {
                    String why = e.detail() == null || e.detail().isBlank() ? e.code() : e.code() + " " + e.detail();
                    jdbc.update("UPDATE biz_outbound SET status = 'FAILED', last_error = ? WHERE id = ?",
                            why.length() > 500 ? why.substring(0, 500) : why, id);
                    t.failed(id, payload, e.code());
                    settled(approvalId);
                });
            }
        } catch (RuntimeException e) {
            log.info("Outbound {} {} attempt {} failed: {}", t.kind(), id, attempts, e.toString());
            retry(id, attempts, e.toString());
        }
        return true;
    }

    private void settled(String approvalId) {
        if (approvalId != null && effects != null) {
            effects.settled(approvalId);
        }
    }

    private void retry(String id, int attempts, String error) {
        long delay = Math.min(600, 10L << Math.min(6, attempts - 1));
        tx.executeWithoutResult(s -> jdbc.update("UPDATE biz_outbound SET next_attempt_at = ?, last_error = ? WHERE id = ?",
                Sql.ts(clock.instant().plusSeconds(delay)), error.length() > 500 ? error.substring(0, 500) : error, id));
    }

    public List<Map<String, Object>> byRef(String refId) {
        return jdbc.query("SELECT id, kind, status, attempts, last_error, created_at, done_at FROM biz_outbound WHERE ref_id = ? ORDER BY created_at",
                (rs, i) -> Map.of("id", rs.getString("id"), "kind", rs.getString("kind"), "status", rs.getString("status"),
                        "attempts", rs.getInt("attempts")), refId);
    }
}
