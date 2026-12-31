package com.basira.biz.approval;

import com.basira.biz.client.Directory;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.iamclient.IamClient;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 审批引擎（第 7 章，自建，代替 Flowable，见第 15 章）。流程是按顺序执行的节点，每个节点指定角色和方式：
 * 或签（ANY，候选人中任一人同意即通过）或会签（ALL，每位候选人各有一个任务，全部同意才通过）。
 * <ul>
 *   <li>候选人在任务创建时计算：组织中持有该角色、状态正常的账号，排除提交人；为空时改为组织管理员；仍为空则审批挂起（stalled），
 *       由组织管理员转办。</li>
 *   <li>审批人提交结果时再次核对：仍持有该角色、账号正常、不是提交人；代管访问会话不能审批。</li>
 *   <li>驳回即结束（回到提交人）；提交人可以撤回；可以转办给同组织持有同一角色的其他人。</li>
 *   <li>审批通过、驳回、撤回时，在同一个事务中调用业务处理器。</li>
 * </ul>
 * 发出的事件（主题 {@code biz.events}）按《通知交付服务详细设计》12.2 提供字段。
 */
public class ApprovalEngine {

    public static final String TOPIC = "biz.events";
    public static final String ACT = "biz.approval:act";
    public static final String MANAGE = "biz.process:manage";
    private static final Logger log = LoggerFactory.getLogger(ApprovalEngine.class);

    private final JdbcTemplate jdbc;
    private final ProcessDefs defs;
    private final Directory directory;
    private final EventPublisher events;
    private final ObjectMapper json;
    private final Clock clock;
    private final org.springframework.beans.factory.ObjectProvider<ApprovalHandler> handlerBeans;
    private volatile Map<String, ApprovalHandler> handlers;

    public ApprovalEngine(JdbcTemplate jdbc, ProcessDefs defs, Directory directory, EventPublisher events, ObjectMapper json,
                          Clock clock, org.springframework.beans.factory.ObjectProvider<ApprovalHandler> handlers) {
        this.jdbc = jdbc;
        this.defs = defs;
        this.directory = directory;
        this.events = events;
        this.json = json;
        this.clock = clock;
        this.handlerBeans = handlers;
    }

    /** 各业务的审批回调（延迟加载：回调所在的服务本身依赖审批引擎）。 */
    private ApprovalHandler handler(String bizType) {
        Map<String, ApprovalHandler> m = handlers;
        if (m == null) {
            m = new HashMap<>();
            for (ApprovalHandler h : handlerBeans.orderedStream().toList()) {
                m.put(h.bizType(), h);
            }
            handlers = m;
        }
        return m.get(bizType);
    }

    public record Submission(String bizType, String bizId, int bizVersion, String title, Map<String, Object> payload) {
    }

    /**
     * 发起审批（在调用方的事务中）。
     * @return 审批 ID；该业务在本组织不需要审批时为空，调用方直接执行业务动作
     */
    public Optional<String> submit(Submission s) {
        BasiraContext ctx = ContextHolder.require();
        if (ctx.delegation() != null) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        ProcessDefs.Plan plan = defs.plan(s.bizType());
        if (plan.nodes().isEmpty()) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        String id = Ids.next("APR");
        String name = null;
        try {
            name = directory.displayName(ctx.actorId());
        } catch (RuntimeException e) {
            log.debug("Cannot load submitter name: {}", e.toString());
        }
        try {
            jdbc.update("""
                    INSERT INTO biz_approval (id, org_id, biz_type, biz_id, biz_version, process_source, process_def_version, nodes,
                      current_node, payload, submitter_id, submitter_name, status, title, submitted_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, 'PENDING', ?, ?)""", id, ctx.orgId(), s.bizType(), s.bizId(),
                    s.bizVersion(), plan.source(), plan.version(), Sql.jsonb(plan.nodes().stream().map(ProcessDefs.Node::toMap).toList()),
                    Sql.jsonb(s.payload() == null ? Map.of() : s.payload()), ctx.actorId(), name, s.title(), Sql.ts(now));
        } catch (DuplicateKeyException e) {
            throw new BasiraException(BizErrors.APPROVAL_PENDING);
        }
        action(id, null, null, "SUBMIT", null);
        openNode(load(id), 0);
        return Optional.of(id);
    }

    private void openNode(Approval a, int index) {
        ProcessDefs.Node node = a.nodes().get(index);
        jdbc.update("UPDATE biz_approval SET current_node = ?, version = version + 1 WHERE id = ?", index, a.id());
        String role = node.roleCode();
        // 候选人必须持有最低要求的权限点（评审 Z28：例如内容审批要能阅读审批对象），提交人除外
        List<String> candidates = candidates(a.orgId(), role, a.submitterId(), defs.policy(a.bizType()).requiredPermissions());
        if (candidates.isEmpty() && node.fallbackRole() != null) {
            // 流程中为该节点配置的兜底角色（决策 3 方案 B）：同样要持有最低权限点，留痕但不算异常兜底
            List<String> alt = candidates(a.orgId(), node.fallbackRole(), a.submitterId(), defs.policy(a.bizType()).requiredPermissions());
            if (!alt.isEmpty()) {
                jdbc.update("""
                        INSERT INTO biz_approval_action (id, org_id, approval_id, task_id, node_name, actor_id, action, comment, acted_at)
                        VALUES (?, ?, ?, NULL, ?, 'system', 'FALLBACK', ?, ?)""", Ids.next("APA"), a.orgId(), a.id(), node.name(),
                        role + " → " + node.fallbackRole(), Sql.ts(clock.instant()));
                role = node.fallbackRole();
                candidates = alt;
            }
        }
        if (candidates.isEmpty() && !"ORG_ADMIN".equals(role)) {
            // 没有合格的审批人：过渡期内由组织管理员兜底（第 7 节决策 3 的过渡方案），但必须留痕并通知安全管理员
            List<String> admins = candidates(a.orgId(), "ORG_ADMIN", a.submitterId(), List.of(ACT));
            if (!admins.isEmpty()) {
                fallback(a, node);
            }
            role = "ORG_ADMIN";
            candidates = admins;
        }
        Instant now = clock.instant();
        Instant due = node.timeoutHours() == null ? null : now.plus(Duration.ofHours(node.timeoutHours()));
        if (candidates.isEmpty()) {
            jdbc.update("UPDATE biz_approval SET stalled = true WHERE id = ?", a.id());
            log.warn("Approval {} node {} has no candidates in {}", a.id(), node.name(), a.orgId());
        }
        List<List<String>> groups = new ArrayList<>();
        if ("ALL".equals(node.mode()) && candidates.size() > 1) {
            candidates.forEach(c -> groups.add(List.of(c)));
        } else {
            groups.add(candidates);
        }
        for (List<String> g : groups) {
            String taskId = Ids.next("TSK");
            jdbc.update("""
                    INSERT INTO biz_approval_task (id, org_id, approval_id, node_index, node_name, role_code, mode, candidates,
                      status, due_at, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)""", taskId, a.orgId(), a.id(),
                    index, node.name(), role, node.mode(), Sql.array(g), due == null ? null : Sql.ts(due), Sql.ts(now));
            Map<String, Object> d = taskEvent(taskId, 1, a);
            d.put("candidates", g);
            d.put("due_at", due == null ? null : due.toString());
            events.publish(TOPIC, taskId, "approval.task-created", d);
        }
    }

    private List<String> candidates(String org, String role, String submitter, List<String> permissions) {
        return directory.withRole(org, role, permissions).stream().map(IamClient.AccountInfo::id).filter(x -> !x.equals(submitter))
                .distinct().toList();
    }

    /** 任务的审批人必须持有的权限点：兜底给组织管理员的任务只要求能审批。 */
    private List<String> requiredFor(Approval a, Task t) {
        ProcessDefs.Node node = t.nodeIndex() < a.nodes().size() ? a.nodes().get(t.nodeIndex()) : null;
        boolean configured = node != null && (t.roleCode().equals(node.roleCode()) || t.roleCode().equals(node.fallbackRole()));
        return configured ? defs.policy(a.bizType()).requiredPermissions() : List.of(ACT);
    }

    private boolean qualifies(Approval a, Task t, String accountId) {
        return directory.withRole(a.orgId(), t.roleCode(), requiredFor(a, t)).stream().anyMatch(x -> x.id().equals(accountId));
    }

    /** 兜底留痕：审批记录中加一条“转给组织管理员”，并发事件（通知服务据此通知平台安全管理员）。 */
    private void fallback(Approval a, ProcessDefs.Node node) {
        jdbc.update("""
                INSERT INTO biz_approval_action (id, org_id, approval_id, task_id, node_name, actor_id, action, comment, acted_at)
                VALUES (?, ?, ?, NULL, ?, 'system', 'FALLBACK', ?, ?)""", Ids.next("APA"), a.orgId(), a.id(), node.name(),
                node.roleCode() + " → ORG_ADMIN", Sql.ts(clock.instant()));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("approval_id", a.id());
        d.put("biz_type", a.bizType());
        d.put("title", a.title());
        d.put("node_name", node.name());
        d.put("role_code", node.roleCode());
        events.publish(TOPIC, a.id(), "approval.fallback", d);
        log.warn("Approval {} node {}: no qualified {} in {}, fell back to ORG_ADMIN", a.id(), node.name(), node.roleCode(), a.orgId());
    }

    private Map<String, Object> taskEvent(String taskId, int version, Approval a) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("task_id", taskId);
        d.put("task_version", version);
        d.put("approval_id", a.id());
        d.put("biz_type", a.bizType());
        d.put("title", a.title());
        d.put("submitter_name", a.submitterName());
        return d;
    }

    /** 同意或驳回。 */
    @Transactional
    public Map<String, Object> act(String taskId, boolean approve, String comment) {
        return act(taskId, approve, comment, null);
    }

    /** {@code decision}：随同意提交的决定（见 {@link ApprovalHandler#decide}），只在同意时有效。 */
    @Transactional
    public Map<String, Object> act(String taskId, boolean approve, String comment, Map<String, Object> decision) {
        BasiraContext ctx = ContextHolder.require();
        if (ctx.delegation() != null || !ctx.hasPermission(ACT)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        Task t = task(taskId, true);
        Approval a = load(t.approvalId());
        if (!"OPEN".equals(t.status()) || !"PENDING".equals(a.status())) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.approval.state", a.status()));
        }
        if (!t.candidates().contains(ctx.actorId()) || ctx.actorId().equals(a.submitterId())) {
            throw new BasiraException(BizErrors.NOT_CANDIDATE);
        }
        // 再次核对：仍持有该角色、账号状态正常
        if (!qualifies(a, t, ctx.actorId())) {
            throw new BasiraException(BizErrors.NOT_CANDIDATE);
        }
        if (approve && decision != null) {
            ApprovalHandler h = handler(a.bizType());
            Map<String, Object> normalized = h.decide(new ApprovalHandler.Context(a.id(), a.orgId(), a.bizType(), a.bizId(), a.bizVersion(),
                    a.payload(), a.submitterId(), ctx.actorId(), a.title()), decision);
            jdbc.update("UPDATE biz_approval SET payload = payload || ? WHERE id = ?", Sql.jsonb(Map.of("decision", normalized)), a.id());
            a = load(a.id());
        }
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE biz_approval_task SET status = 'DONE', outcome = ?, completed_by = ?, completed_at = ?, task_version = task_version + 1
                WHERE id = ?""", approve ? "APPROVED" : "REJECTED", ctx.actorId(), Sql.ts(now), taskId);
        action(a.id(), taskId, t.nodeName(), approve ? "APPROVE" : "REJECT", comment);
        events.publish(TOPIC, taskId, "approval.task-completed", Map.of("task_id", taskId, "task_version", t.version() + 1,
                "completed_by", ctx.actorId(), "approval_id", a.id()));
        if (!approve) {
            cancelOpen(a.id(), ctx.actorId());
            finish(a, "REJECTED", ctx.actorId());
        } else {
            Integer open = jdbc.queryForObject("""
                    SELECT count(*) FROM biz_approval_task WHERE approval_id = ? AND node_index = ? AND status = 'OPEN'""",
                    Integer.class, a.id(), t.nodeIndex());
            boolean nodeDone = "ANY".equals(t.mode()) || open == 0;
            if (nodeDone) {
                cancelOpen(a.id(), ctx.actorId());
                if (t.nodeIndex() + 1 < a.nodes().size()) {
                    openNode(a, t.nodeIndex() + 1);
                } else {
                    finish(a, "APPROVED", ctx.actorId());
                }
            }
        }
        return detail(a.id());
    }

    /** 提交人撤回进行中的审批。 */
    @Transactional
    public Map<String, Object> withdraw(String approvalId, String comment) {
        BasiraContext ctx = ContextHolder.require();
        Approval a = load(approvalId);
        if (!a.submitterId().equals(ctx.actorId())) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        if (!"PENDING".equals(a.status())) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.approval.state", a.status()));
        }
        cancelOpen(a.id(), ctx.actorId());
        action(a.id(), null, null, "WITHDRAW", comment);
        finish(a, "WITHDRAWN", ctx.actorId());
        return detail(a.id());
    }

    /** 转办：交给同组织持有同一角色的其他人。候选人本人或流程管理员（组织管理员）可以转办，后者用于处理挂起的审批。 */
    @Transactional
    public Map<String, Object> transfer(String taskId, String toAccount, String comment) {
        BasiraContext ctx = ContextHolder.require();
        if (ctx.delegation() != null) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        Task t = task(taskId, true);
        Approval a = load(t.approvalId());
        if (!"OPEN".equals(t.status())) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.approval.state", t.status()));
        }
        boolean candidate = t.candidates().contains(ctx.actorId()) && ctx.hasPermission(ACT);
        if (!candidate && !ctx.hasPermission(MANAGE)) {
            throw new BasiraException(BizErrors.NOT_CANDIDATE);
        }
        if (toAccount.equals(a.submitterId()) || t.candidates().contains(toAccount)
                || !qualifies(a, t, toAccount)) {
            throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.approval.transfer_target"));
        }
        List<String> next = new ArrayList<>(t.candidates());
        if (candidate) {
            next.remove(ctx.actorId());
        }
        next.add(toAccount);
        jdbc.update("UPDATE biz_approval_task SET candidates = ?, task_version = task_version + 1 WHERE id = ?",
                Sql.array(next), taskId);
        jdbc.update("UPDATE biz_approval SET stalled = false WHERE id = ?", a.id());
        action(a.id(), taskId, t.nodeName(), "TRANSFER", (comment == null ? "" : comment + " ") + "→ " + toAccount);
        Map<String, Object> d = taskEvent(taskId, t.version() + 1, a);
        d.put("candidates", next);
        d.put("due_at", t.dueAt() == null ? null : t.dueAt().toString());
        events.publish(TOPIC, taskId, "approval.task-reassigned", d);
        return detail(a.id());
    }

    private void cancelOpen(String approvalId, String by) {
        List<Map<String, Object>> open = jdbc.queryForList(
                "SELECT id, task_version FROM biz_approval_task WHERE approval_id = ? AND status = 'OPEN'", approvalId);
        for (Map<String, Object> o : open) {
            jdbc.update("UPDATE biz_approval_task SET status = 'CANCELLED', completed_at = ?, task_version = task_version + 1 WHERE id = ?",
                    Sql.ts(clock.instant()), o.get("id"));
            events.publish(TOPIC, (String) o.get("id"), "approval.task-completed", Map.of("task_id", o.get("id"),
                    "task_version", ((Number) o.get("task_version")).intValue() + 1, "completed_by", by, "approval_id", approvalId));
        }
    }

    private void finish(Approval a, String outcome, String actor) {
        ApprovalHandler h = handler(a.bizType());
        if (h == null) {
            throw new IllegalStateException("No approval handler for " + a.bizType());
        }
        ApprovalHandler.Context c = new ApprovalHandler.Context(a.id(), a.orgId(), a.bizType(), a.bizId(), a.bizVersion(),
                a.payload(), a.submitterId(), actor, a.title());
        if ("APPROVED".equals(outcome)) {
            // 业务方最后核对（如研判依据在提交后是否动摇）：不通过时抛出异常，整个审批操作回滚
            h.beforeApprove(c);
        }
        jdbc.update("UPDATE biz_approval SET status = ?, finished_at = ?, stalled = false, version = version + 1 WHERE id = ?",
                outcome, Sql.ts(clock.instant()), a.id());
        switch (outcome) {
            // 回调中登记的后台动作与本审批关联，执行完或失败时更新审批的执行状态（评审 Z26）
            case "APPROVED" -> com.basira.biz.outbound.Outbound.forApproval(a.id(), () -> h.onApproved(c));
            case "REJECTED" -> h.onRejected(c);
            default -> h.onWithdrawn(c);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("approval_id", a.id());
        d.put("outcome", outcome);
        d.put("submitter_id", a.submitterId());
        d.put("title", a.title());
        d.put("biz_type", a.bizType());
        d.put("biz_id", a.bizId());
        events.publish(TOPIC, a.id(), "approval.finished", d);
    }

    private void action(String approvalId, String taskId, String node, String action, String comment) {
        BasiraContext ctx = ContextHolder.require();
        jdbc.update("""
                INSERT INTO biz_approval_action (id, org_id, approval_id, task_id, node_name, actor_id, action, comment, acted_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", Ids.next("APA"), ctx.orgId(), approvalId, taskId, node, ctx.actorId(),
                action, comment == null ? null : (comment.length() > 2000 ? comment.substring(0, 2000) : comment),
                Sql.ts(clock.instant()));
    }

    /** 超时提醒（调用方以任务所属组织的上下文、在事务中执行）：不自动通过或驳回。 */
    public void overdue(String taskId) {
        Task t = task(taskId, true);
        if (!"OPEN".equals(t.status())) {
            return;
        }
        Approval a = load(t.approvalId());
        jdbc.update("UPDATE biz_approval_task SET overdue_sent = true WHERE id = ?", taskId);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("approval_id", a.id());
        d.put("task_id", taskId);
        d.put("title", a.title());
        d.put("candidates", t.candidates());
        d.put("submitter_id", a.submitterId());
        events.publish(TOPIC, taskId + ":overdue", "approval.task-overdue", d);
    }

    // ---------------------------------------------------------------- 查询

    public List<Map<String, Object>> todo() {
        String me = ContextHolder.require().actorId();
        return jdbc.query("""
                SELECT t.*, a.biz_type, a.biz_id, a.title, a.submitter_id, a.submitter_name, a.submitted_at
                FROM biz_approval_task t JOIN biz_approval a ON a.id = t.approval_id
                WHERE t.status = 'OPEN' AND ? = ANY (t.candidates) ORDER BY t.created_at""", (rs, i) -> taskRow(rs, true), me);
    }

    public List<Map<String, Object>> done() {
        String me = ContextHolder.require().actorId();
        return jdbc.query("""
                SELECT t.*, a.biz_type, a.biz_id, a.title, a.submitter_id, a.submitter_name, a.submitted_at
                FROM biz_approval_task t JOIN biz_approval a ON a.id = t.approval_id
                WHERE t.completed_by = ? AND t.status = 'DONE' ORDER BY t.completed_at DESC LIMIT 200""",
                (rs, i) -> taskRow(rs, true), me);
    }

    public List<Map<String, Object>> mine() {
        String me = ContextHolder.require().actorId();
        return jdbc.query("SELECT * FROM biz_approval WHERE submitter_id = ? ORDER BY submitted_at DESC LIMIT 200",
                (rs, i) -> approvalRow(rs), me);
    }

    public Map<String, Object> detail(String id) {
        List<Map<String, Object>> a = jdbc.query("SELECT * FROM biz_approval WHERE id = ?", (rs, i) -> approvalRow(rs), id);
        if (a.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        Map<String, Object> out = a.get(0);
        out.put("tasks", jdbc.query("SELECT * FROM biz_approval_task WHERE approval_id = ? ORDER BY node_index, created_at",
                (rs, i) -> taskRow(rs, false), id));
        out.put("actions", jdbc.query("SELECT * FROM biz_approval_action WHERE approval_id = ? ORDER BY acted_at, id", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("action", rs.getString("action"));
            m.put("actor_id", rs.getString("actor_id"));
            m.put("node_name", rs.getString("node_name"));
            m.put("comment", rs.getString("comment"));
            m.put("acted_at", Sql.iso(rs, "acted_at"));
            return m;
        }, id));
        return out;
    }

    /**
     * 审批对象（审批即知悉，决策 3）：只给本审批的提交人、任务候选人和处理人；读取记入审计（控制器上的 @Audited）。
     */
    public Map<String, Object> subject(String id) {
        String me = ContextHolder.require().actorId();
        Approval a = load(id);
        Integer involved = jdbc.queryForObject("""
                SELECT count(*) FROM biz_approval_task WHERE approval_id = ? AND (? = ANY(candidates) OR completed_by = ?)""",
                Integer.class, id, me, me);
        if (!me.equals(a.submitterId()) && (involved == null || involved == 0)) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        Map<String, Object> view = handler(a.bizType()).view(new ApprovalHandler.Context(a.id(), a.orgId(), a.bizType(), a.bizId(),
                a.bizVersion(), a.payload(), a.submitterId(), me, a.title()));
        return view == null ? Map.of("kind", "none") : view;
    }

    /**
     * 审批通过后的后台动作有了结果（{@link com.basira.biz.outbound.Outbound} 在任务状态更新的事务中回调，评审 Z26）：
     * 全部完成 → DONE；有失败 → FAILED，并通知提交人和本审批的各位审批人。审批状态仍是“已通过”，执行状态说明数据有没有跟上。
     */
    public void effectSettled(String approvalId) {
        Map<String, Object> agg = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE status = 'FAILED') AS failed, count(*) FILTER (WHERE status = 'PENDING') AS pending,
                       (SELECT last_error FROM biz_outbound WHERE approval_id = ? AND status = 'FAILED' ORDER BY created_at DESC LIMIT 1) AS error
                FROM biz_outbound WHERE approval_id = ?""", approvalId, approvalId);
        long failed = ((Number) agg.get("failed")).longValue();
        long pending = ((Number) agg.get("pending")).longValue();
        String status = failed > 0 ? "FAILED" : pending > 0 ? "PENDING" : "DONE";
        List<Map<String, Object>> before = jdbc.queryForList(
                "SELECT effect_status, submitter_id, title, biz_type, biz_id FROM biz_approval WHERE id = ? FOR UPDATE", approvalId);
        if (before.isEmpty()) {
            return;
        }
        Map<String, Object> a = before.get(0);
        jdbc.update("UPDATE biz_approval SET effect_status = ?, effect_error = ?, effect_updated_at = ? WHERE id = ?",
                status, failed > 0 ? agg.get("error") : null, Sql.ts(clock.instant()), approvalId);
        if ("FAILED".equals(status) && !"FAILED".equals(a.get("effect_status"))) {
            List<String> approvers = jdbc.queryForList(
                    "SELECT DISTINCT actor_id FROM biz_approval_action WHERE approval_id = ? AND action = 'APPROVE'", String.class, approvalId);
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("approval_id", approvalId);
            d.put("title", a.get("title"));
            d.put("biz_type", a.get("biz_type"));
            d.put("biz_id", a.get("biz_id"));
            d.put("submitter_id", a.get("submitter_id"));
            d.put("approvers", approvers);
            d.put("error", agg.get("error"));
            events.publish(TOPIC, approvalId + ":effect-failed", "approval.effect-failed", d);
        }
    }

    /** 某业务对象进行中的审批。 */
    public Optional<String> pending(String bizType, String bizId) {
        return jdbc.query("SELECT id FROM biz_approval WHERE biz_type = ? AND biz_id = ? AND status = 'PENDING'",
                (rs, i) -> rs.getString(1), bizType, bizId).stream().findFirst();
    }

    /**
     * 正在审批中的图谱对象（评审：审批期间锁定实体和关系）：关系确认、可信降级以对象本身为审批对象；
     * 实体合并、拆分涉及的实体从载荷中的 keep_id、merge_ids、merged_id 取得。返回 对象 ID → 审批 ID。
     */
    public Map<String, String> lockedGraphObjects(java.util.Collection<String> ids) {
        if (ids.isEmpty()) {
            return Map.of();
        }
        String[] a = Sql.array(ids);
        Map<String, String> out = new java.util.LinkedHashMap<>();
        jdbc.query("""
                SELECT id, biz_id, payload::text AS payload FROM biz_approval WHERE status = 'PENDING'
                  AND biz_type IN ('relation_verify', 'trust_demote', 'entity_merge', 'entity_split')
                  AND (biz_id = ANY(?) OR payload->>'keep_id' = ANY(?) OR payload->>'merged_id' = ANY(?)
                       OR jsonb_exists_any(payload->'merge_ids', ?))""", rs -> {
            java.util.Set<String> hit = new java.util.HashSet<>();
            hit.add(rs.getString("biz_id"));
            Map<String, Object> p;
            try {
                p = json.readValue(rs.getString("payload"), new TypeReference<Map<String, Object>>() { });
            } catch (Exception e) {
                p = Map.of();
            }
            if (p.get("keep_id") != null) {
                hit.add(String.valueOf(p.get("keep_id")));
            }
            if (p.get("merged_id") != null) {
                hit.add(String.valueOf(p.get("merged_id")));
            }
            if (p.get("merge_ids") instanceof List<?> l) {
                l.forEach(x -> hit.add(String.valueOf(x)));
            }
            for (String id : ids) {
                if (hit.contains(id)) {
                    out.putIfAbsent(id, rs.getString("id"));
                }
            }
        }, a, a, a, a);
        return out;
    }

    /** 通知交付服务对账用（12.2）。 */
    public List<Map<String, Object>> openTasks() {
        return jdbc.query("""
                SELECT t.id, t.task_version, t.approval_id, a.biz_type, a.title, t.candidates, t.due_at
                FROM biz_approval_task t JOIN biz_approval a ON a.id = t.approval_id WHERE t.status = 'OPEN' ORDER BY t.created_at""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("task_id", rs.getString("id"));
                    m.put("task_version", rs.getInt("task_version"));
                    m.put("approval_id", rs.getString("approval_id"));
                    m.put("biz_type", rs.getString("biz_type"));
                    m.put("title", rs.getString("title"));
                    m.put("candidates", Sql.strings(rs, "candidates"));
                    m.put("due_at", Sql.iso(rs, "due_at"));
                    return m;
                });
    }

    // ---------------------------------------------------------------- 行

    record Approval(String id, String orgId, String bizType, String bizId, int bizVersion, List<ProcessDefs.Node> nodes,
                    Map<String, Object> payload, String submitterId, String submitterName, String status, String title) {
    }

    record Task(String id, String approvalId, int nodeIndex, String nodeName, String roleCode, String mode,
                List<String> candidates, String status, int version, Instant dueAt) {
    }

    private Approval load(String id) {
        List<Approval> l = jdbc.query("SELECT *, nodes::text AS nodes_text, payload::text AS payload_text FROM biz_approval WHERE id = ? FOR UPDATE",
                (rs, i) -> {
                    try {
                        return new Approval(rs.getString("id"), rs.getString("org_id"), rs.getString("biz_type"),
                                rs.getString("biz_id"), rs.getInt("biz_version"), defs.nodes(rs.getString("nodes_text")),
                                json.readValue(rs.getString("payload_text"), new TypeReference<Map<String, Object>>() { }),
                                rs.getString("submitter_id"), rs.getString("submitter_name"), rs.getString("status"),
                                rs.getString("title"));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }, id);
        if (l.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        return l.get(0);
    }

    private Task task(String id, boolean lock) {
        List<Task> l = jdbc.query("SELECT * FROM biz_approval_task WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> new Task(rs.getString("id"), rs.getString("approval_id"), rs.getInt("node_index"),
                        rs.getString("node_name"), rs.getString("role_code"), rs.getString("mode"), Sql.strings(rs, "candidates"),
                        rs.getString("status"), rs.getInt("task_version"), Sql.instant(rs, "due_at")), id);
        if (l.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        return l.get(0);
    }

    private static Map<String, Object> approvalRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("biz_type", rs.getString("biz_type"));
        m.put("biz_id", rs.getString("biz_id"));
        m.put("biz_version", rs.getInt("biz_version"));
        m.put("title", rs.getString("title"));
        m.put("status", rs.getString("status"));
        m.put("stalled", rs.getBoolean("stalled"));
        m.put("current_node", rs.getInt("current_node"));
        m.put("nodes", Sql.list(rs, "nodes"));
        m.put("process_source", rs.getString("process_source"));
        m.put("submitter_id", rs.getString("submitter_id"));
        m.put("submitter_name", rs.getString("submitter_name"));
        m.put("submitted_at", Sql.iso(rs, "submitted_at"));
        m.put("finished_at", Sql.iso(rs, "finished_at"));
        m.put("effect_status", rs.getString("effect_status"));
        m.put("effect_error", rs.getString("effect_error"));
        m.put("effect_updated_at", Sql.iso(rs, "effect_updated_at"));
        return m;
    }

    private static Map<String, Object> taskRow(ResultSet rs, boolean withApproval) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("task_id", rs.getString("id"));
        m.put("approval_id", rs.getString("approval_id"));
        m.put("node_index", rs.getInt("node_index"));
        m.put("node_name", rs.getString("node_name"));
        m.put("role_code", rs.getString("role_code"));
        m.put("mode", rs.getString("mode"));
        m.put("candidates", Sql.strings(rs, "candidates"));
        m.put("status", rs.getString("status"));
        m.put("outcome", rs.getString("outcome"));
        m.put("completed_by", rs.getString("completed_by"));
        m.put("task_version", rs.getInt("task_version"));
        m.put("due_at", Sql.iso(rs, "due_at"));
        if (withApproval) {
            m.put("biz_type", rs.getString("biz_type"));
            m.put("biz_id", rs.getString("biz_id"));
            m.put("title", rs.getString("title"));
            m.put("submitter_id", rs.getString("submitter_id"));
            m.put("submitter_name", rs.getString("submitter_name"));
        }
        return m;
    }

    static String requireComment(Map<String, Object> body) {
        return Json.text(body, "comment", 2000, false);
    }
}
