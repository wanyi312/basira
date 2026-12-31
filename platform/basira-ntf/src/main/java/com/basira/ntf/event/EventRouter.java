package com.basira.ntf.event;

import com.basira.ntf.delivery.DeliveryService;
import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.Level;
import com.basira.ntf.grant.GrantService;
import com.basira.ntf.message.MessageService;
import com.basira.ntf.message.Notification;
import com.basira.ntf.push.BusMessage;
import com.basira.ntf.push.Pusher;
import com.basira.ntf.recipient.Audience;
import com.basira.ntf.recipient.RecipientRule;
import com.basira.ntf.support.OrgScope;
import com.basira.ntf.todo.TodoService;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.event.EventEnvelope;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 按事件类型生成待办、消息、交付和推送（《通知交付服务详细设计》1.1、第 3、5 章）。
 * 在事件所属组织（消息头 org_id）的上下文和事务中执行。事件数据的字段见《通知交付服务详细设计》12 章“事件数据约定”。
 * <p>
 * 收件人只能在事件所属组织内；以下几处跨组织是业务本身的要求，在代码中写死，不接受事件数据指定其他组织：
 * 平台类事件发给平台角色（写在 PLATFORM 下）、配额用尽同时通知平台、代管申请通知目标组织、跨组织授权（见 {@link GrantService}）。
 */
@Component
public class EventRouter {


    private final MessageService messages;
    private final TodoService todos;
    private final DeliveryService deliveries;
    private final GrantService grants;
    private final Pusher pusher;
    private final OrgScope orgScope;

    public EventRouter(MessageService messages, TodoService todos, DeliveryService deliveries, GrantService grants,
                       Pusher pusher, OrgScope orgScope) {
        this.messages = messages;
        this.todos = todos;
        this.deliveries = deliveries;
        this.grants = grants;
        this.pusher = pusher;
        this.orgScope = orgScope;
    }

    /** @return 是否处理了该类型 */
    public boolean route(EventEnvelope e) {
        Map<String, Object> d = e.data();
        String org = e.orgId();
        String ev = e.eventId();
        switch (e.type()) {
            // ---------- 审批 ----------
            case "approval.task-created", "approval.task-reassigned" -> {
                TodoService.Task t = task(d);
                Set<String> opened = todos.upsert(org, t, false);
                if (!opened.isEmpty()) {
                    messages.send(Notification.of(Category.APPROVAL_TODO,
                            params(d, "title", "submitter_name"), target("approval", t.approvalId()), ev),
                            Audience.of(org, RecipientRule.accounts(opened)));
                }
            }
            case "approval.task-completed" -> todos.completed(org, str(d, "task_id"), integer(d, "task_version"),
                    str(d, "completed_by"));
            case "approval.task-overdue" -> {
                List<String> to = new ArrayList<>(strings(d.get("candidates")));
                add(to, str(d, "submitter_id"));
                send(org, Notification.of(Category.APPROVAL_OVERDUE, params(d, "title"),
                        target("approval", str(d, "approval_id")), ev), RecipientRule.accounts(to));
            }
            case "approval.finished" -> {
                todos.finished(org, str(d, "approval_id"));
                Category c = switch (String.valueOf(d.get("outcome"))) {
                    case "APPROVED" -> Category.APPROVAL_APPROVED;
                    case "REJECTED" -> Category.APPROVAL_REJECTED;
                    default -> null; // 撤回是提交人自己的操作，不通知
                };
                if (c != null && d.get("submitter_id") != null) {
                    send(org, Notification.of(c, params(d, "title"), target("approval", str(d, "approval_id")), ev),
                            List.of(RecipientRule.account(str(d, "submitter_id"))));
                }
            }
            // 审批通过后的动作没有执行成功（评审 Z26）：通知提交人和各位审批人
            case "approval.effect-failed" -> {
                List<String> to = new ArrayList<>(strings(d.get("approvers")));
                add(to, str(d, "submitter_id"));
                Map<String, Object> p = new LinkedHashMap<>(params(d, "title"));
                p.put("error", String.valueOf(d.getOrDefault("error", "")));
                send(org, Notification.of(Category.APPROVAL_EFFECT_FAILED, p, target("approval", str(d, "approval_id")), ev),
                        RecipientRule.accounts(to));
            }
            // 没有合格审批人、兜底给组织管理员：通知平台安全管理员（第 7 节决策 3 的过渡方案）
            case "approval.fallback" -> {
                Map<String, Object> p = new LinkedHashMap<>(params(d, "title", "node_name", "role_code"));
                p.put("org", org);
                platform(Notification.of(Category.APPROVAL_FALLBACK, p, null, ev), "SEC_ADMIN");
            }
            case "biz.process.changed" -> send(org, Notification.of(Category.PROCESS_CHANGED, params(d, "biz_type", "version"), null, ev),
                    List.of(RecipientRule.role(org, "ORG_ADMIN"), RecipientRule.role(org, "REVIEWER")));
            // ---------- 告警 ----------
            case "biz.alert.created" -> {
                List<RecipientRule> rules = RecipientRule.parse(d.get("recipients"));
                if (rules.isEmpty()) {
                    rules = List.of(RecipientRule.role(org, "REVIEWER"), RecipientRule.role(org, "MEMBER"));
                }
                Level level = Level.ofSeverity(d.get("level"));
                messages.send(new Notification(Category.ALERT_NEW, level, params(d, "title"),
                        target("alert", str(d, "alert_id")), ev), new Audience(org, rules, Set.copyOf(strings(d.get("exclude")))));
                Map<String, Object> feed = new LinkedHashMap<>();
                feed.put("type", "alert.feed");
                feed.put("id", str(d, "alert_id"));
                feed.put("title", String.valueOf(d.getOrDefault("title", "")));
                feed.put("level", level.name());
                feed.put("at", e.occurredAt().toString());
                pusher.topicAfterCommit(org, "alerts", feed);
            }
            case "biz.alert.sla-breached" -> {
                // 按超时的阶段通知（评审 Z52 系统内部分）：等待认领 → 审核员和处理人；等待处置 → 处理人和审核员；
                // 等待升级对象接手 → 升级对象和审核员。最后一次提醒另外通知组织管理员。
                List<RecipientRule> rules = new ArrayList<>(List.of(RecipientRule.role(org, "REVIEWER")));
                if (d.get("assignee_id") != null) {
                    rules.add(RecipientRule.account(str(d, "assignee_id")));
                }
                if ("ESCALATED".equals(d.get("stage")) && d.get("escalated_to") != null) {
                    rules.add(escalationRecipient(org, str(d, "escalated_to")));
                }
                if (Boolean.TRUE.equals(d.get("final"))) {
                    rules.add(RecipientRule.role(org, "ORG_ADMIN"));
                }
                messages.send(new Notification(Category.ALERT_SLA, atLeastImportant(Level.ofSeverity(d.get("level"))),
                        params(d, "title"), target("alert", str(d, "alert_id")), ev), Audience.of(org, rules));
            }
            case "biz.alert.status-changed" -> alertStatusChanged(org, d, ev, e);
            // ---------- 报告 ----------
            case "biz.report.published" -> deliveries.published(org, str(d, "report_id"), String.valueOf(d.getOrDefault("title", "")),
                    (String) d.get("author_id"), Boolean.TRUE.equals(d.get("require_ack")),
                    RecipientRule.parse(d.get("recipients")), ev);
            case "biz.report.revoked" -> {
                deliveries.revoked(org, str(d, "report_id"), ev);
                grants.revokeForReport(str(d, "report_id"));
            }
            case "biz.report.cross-org-approved" -> grants.approved(org, str(d, "report_id"),
                    String.valueOf(d.getOrDefault("title", "")), str(d, "target_org_id"), str(d, "approval_id"),
                    d.get("expires_at") == null ? null : Instant.parse(d.get("expires_at").toString()),
                    strings(d.get("target_accounts")), ev);
            case "biz.public-graph.issue-reported" -> {
                if (Orgs.PUBLIC.equals(org)) {
                    send(org, Notification.of(Category.PUBLIC_ISSUE, params(d, "object_name"),
                            target("public-issue", str(d, "issue_id")), ev), List.of(RecipientRule.role(org, "PUBLIC_CURATOR")));
                }
            }
            // ---------- 研判、任务、上传 ----------
            case "data.assessment.basis-changed" -> sendIfPresent(org, d.get("author_id"), Notification.of(
                    Category.ASSESSMENT_BASIS_CHANGED, params(d, "title"), target("assessment", str(d, "assessment_id")), ev));
            case "data.assessment.expiring" -> sendIfPresent(org, d.get("author_id"), Notification.of(
                    Category.ASSESSMENT_EXPIRING, expiryParams(d), target("assessment", str(d, "assessment_id")), ev));
            case "data.assessment.expired" -> sendIfPresent(org, d.get("author_id"), Notification.of(
                    Category.ASSESSMENT_EXPIRED, expiryParams(d), target("assessment", str(d, "assessment_id")), ev));
            case "task.status-changed" -> taskStatus(e, d);
            case "source.upload.rejected" -> sendIfPresent(org, d.get("uploader_id"), Notification.of(
                    Category.UPLOAD_REJECTED, params(d, "file_name"), target("upload", str(d, "upload_id")), ev));
            // ---------- 平台运维、安全 ----------
            case "source.health-changed" -> platform(new Notification(Category.SOURCE_HEALTH, Level.ofSeverity(d.get("status")),
                    params(d, "source_name", "status"), target("source", str(d, "source_id")), ev), "SYS_ADMIN");
            case "source.billing.limit-reached" -> platform(Notification.of(Category.SOURCE_LIMIT,
                    params(d, "source_name"), target("source", str(d, "source_id")), ev), "SYS_ADMIN");
            case "me.provider.health-changed", "model.provider.health-changed" -> platform(Notification.of(
                    Category.MODEL_HEALTH, params(d, "provider", "status"), target("provider", str(d, "provider")), ev), "SYS_ADMIN");
            case "me.asset.exposure" -> {
                Map<String, Object> p = new LinkedHashMap<>(params(d, "asset_id", "from", "to"));
                p.put("org", org);
                p.put("steps", d.get("steps") instanceof List<?> l ? String.valueOf(l.size()) : "0");
                platform(Notification.of(Category.CLASSIFICATION_EXPOSURE, p, null, ev), "SEC_ADMIN");
            }
            case "me.capacity.backlog" -> platform(Notification.of(Category.MODEL_BACKLOG,
                    params(d, "capability", "waiting", "oldest_wait_minutes"), target("capacity", str(d, "capability")), ev),
                    "SYS_ADMIN");
            case "me.quota.exhausted", "model.quota.exhausted" -> {
                Notification n = Notification.of(Category.QUOTA_EXHAUSTED,
                        Map.of("org_name", String.valueOf(d.getOrDefault("org_name", org))), target("org", org), ev);
                if (!Orgs.PLATFORM.equals(org)) {
                    send(org, n, List.of(RecipientRule.role(org, "ORG_ADMIN")));
                }
                platform(n, "SYS_ADMIN");
            }
            case "audit.alert" -> {
                Level level = Level.ofSeverity(d.get("severity"));
                List<String> roles = new ArrayList<>(List.of("SEC_ADMIN", "SEC_AUDITOR"));
                if (level == Level.CRITICAL) {
                    roles.add("SYS_ADMIN");
                }
                platform(new Notification(Category.SECURITY_ALERT, level, params(d, "title"),
                        target("security-alert", str(d, "alert_id")), ev), roles.toArray(String[]::new));
            }
            // ---------- 账号权限 ----------
            case "iam.session.revoked" -> pusher.broadcast(BusMessage.closeSession(str(d, "session_id"),
                    String.valueOf(d.getOrDefault("reason", ""))));
            case "iam.account.authz-changed", "iam.account.disabled" -> pusher.broadcast(BusMessage.evictDirectory());
            // 重置通知写到被重置人所在的组织（操作人可能是平台的安全管理员）
            case "iam.account.mfa-reset" -> sendIfPresent(ownOrg(d, org), d.get("account_id"),
                    Notification.of(Category.MFA_RESET, Map.of(), null, ev));
            case "iam.account.password-reset" -> sendIfPresent(ownOrg(d, org), d.get("account_id"),
                    Notification.of(Category.PASSWORD_RESET, Map.of(), null, ev));
            // 管理员凭据重置的双人控制：申请通知可确认的人，确认结果通知申请人
            case "iam.credential-reset.requested" -> platform(Notification.of(Category.CREDENTIAL_RESET_REQUESTED, Map.of(),
                    target("credential-reset", str(d, "request_id")), ev), "SYS_ADMIN", "SEC_AUDITOR");
            case "iam.credential-reset.decided" -> sendIn(Orgs.PLATFORM, Notification.of(Category.CREDENTIAL_RESET_DECIDED,
                    Map.of(),
                    target("credential-reset", str(d, "request_id")), ev), List.of(RecipientRule.account(str(d, "requester_id"))));
            case "iam.delegation.requested", "iam.delegation.activated", "iam.delegation.ended" -> delegation(e, d);
            default -> {
                return false;
            }
        }
        return true;
    }

    private void taskStatus(EventEnvelope e, Map<String, Object> d) {
        String taskId = str(d, "task_id");
        Map<String, Object> progress = new LinkedHashMap<>();
        progress.put("type", "task.progress");
        progress.put("id", taskId);
        progress.put("status", String.valueOf(d.get("status")));
        if (d.get("progress") != null) {
            progress.put("progress", d.get("progress"));
        }
        progress.put("at", e.occurredAt().toString());
        pusher.topicAfterCommit(e.orgId(), "task:" + taskId, progress);
        Category c = switch (String.valueOf(d.get("status"))) {
            case "SUCCEEDED" -> Category.TASK_DONE;
            case "PARTIAL" -> Category.TASK_PARTIAL;
            case "FAILED" -> Category.TASK_FAILED;
            default -> null;
        };
        if (c != null) {
            sendIfPresent(e.orgId(), d.get("created_by"), Notification.of(c, params(d, "title"), target("task", taskId),
                    e.eventId()));
        }
    }

    /** 代管访问：平台的安全管理员审核；目标组织的组织管理员同意，并知道何时生效、结束。 */
    private void delegation(EventEnvelope e, Map<String, Object> d) {
        Category c = switch (e.type()) {
            case "iam.delegation.requested" -> Category.DELEGATION_REQUESTED;
            case "iam.delegation.activated" -> Category.DELEGATION_ACTIVATED;
            default -> Category.DELEGATION_ENDED;
        };
        Notification n = Notification.of(c, Map.of(), target("delegation", str(d, "grant_id")), e.eventId());
        List<RecipientRule> platformRules = new ArrayList<>(List.of(RecipientRule.role(Orgs.PLATFORM, "SEC_ADMIN")));
        if (d.get("requester_id") != null) {
            platformRules.add(RecipientRule.account(str(d, "requester_id")));
        }
        sendIn(Orgs.PLATFORM, n, platformRules);
        String target = (String) d.get("target_org_id");
        if (target != null && !Orgs.PLATFORM.equals(target) && !Orgs.PUBLIC.equals(target)) {
            sendIn(target, n, List.of(RecipientRule.role(target, "ORG_ADMIN")));
        }
    }

    /**
     * 告警状态变化（评审 Z51）：升级通知升级对象，重新打开通知原处理人和审核员，被他人接手通知原处理人；
     * 所有变化都推送到组织的告警频道，打开告警页面的人即时看到状态。操作人本人不收通知。
     */
    private void alertStatusChanged(String org, Map<String, Object> d, String ev, EventEnvelope e) {
        String to = str(d, "to");
        String actor = str(d, "actor_id");
        Set<String> exclude = actor == null ? Set.of() : Set.of(actor);
        Map<String, Object> target = target("alert", str(d, "alert_id"));
        Level level = Level.ofSeverity(d.get("level"));
        if ("ESCALATED".equals(to)) {
            String who = d.get("escalated_to") == null ? "REVIEWER" : str(d, "escalated_to");
            messages.send(new Notification(Category.ALERT_ESCALATED, atLeastImportant(level), params(d, "title"),
                    target, ev), new Audience(org, List.of(escalationRecipient(org, who)), exclude));
        } else if ("REOPENED".equals(to)) {
            List<RecipientRule> rules = new ArrayList<>(List.of(RecipientRule.role(org, "REVIEWER")));
            if (d.get("assignee_id") != null) {
                rules.add(RecipientRule.account(str(d, "assignee_id")));
            }
            messages.send(new Notification(Category.ALERT_REOPENED, atLeastImportant(level), params(d, "title"),
                    target, ev), new Audience(org, rules, exclude));
        }
        Object prev = d.get("previous_assignee_id");
        if (prev != null && d.get("assignee_id") != null && !prev.equals(d.get("assignee_id")) && !prev.toString().equals(actor)) {
            messages.send(new Notification(Category.ALERT_TAKEN_OVER, Category.ALERT_TAKEN_OVER.defaultLevel(), params(d, "title"),
                    target, ev + ":taken"), new Audience(org, List.of(RecipientRule.account(prev.toString())), Set.of()));
        }
        Map<String, Object> feed = new LinkedHashMap<>();
        feed.put("type", "alert.status");
        feed.put("id", str(d, "alert_id"));
        feed.put("status", to);
        feed.put("assignee_id", d.get("assignee_id"));
        feed.put("at", e.occurredAt().toString());
        pusher.topicAfterCommit(org, "alerts", feed);
    }

    /** 升级对象：账号 ID 或本组织的角色代码。 */
    private static RecipientRule escalationRecipient(String org, String who) {
        return who.startsWith("ACC-") ? RecipientRule.account(who) : RecipientRule.role(org, who);
    }

    private static Level atLeastImportant(Level l) {
        return l.atLeast(Level.IMPORTANT) ? l : Level.IMPORTANT;
    }

    /** 平台类消息：只发给平台角色，写在 PLATFORM 下。 */
    private void platform(Notification n, String... roles) {
        List<RecipientRule> rules = java.util.Arrays.stream(roles).map(r -> RecipientRule.role(Orgs.PLATFORM, r)).toList();
        sendIn(Orgs.PLATFORM, n, rules);
    }

    private void sendIn(String orgId, Notification n, List<RecipientRule> rules) {
        String current = com.basira.sdk.context.ContextHolder.require().orgId();
        if (current.equals(orgId)) {
            send(orgId, n, rules);
        } else {
            orgScope.run(orgId, () -> send(orgId, n, rules));
        }
    }

    private void send(String org, Notification n, List<RecipientRule> rules) {
        if (!rules.isEmpty()) {
            messages.send(n, Audience.of(org, rules));
        }
    }

    private void sendIfPresent(String org, Object accountId, Notification n) {
        if (accountId != null) {
            sendIn(org, n, List.of(RecipientRule.account(accountId.toString())));
        }
    }

    private static String ownOrg(Map<String, Object> d, String fallback) {
        Object o = d.get("org_id");
        return o == null || o.toString().isBlank() ? fallback : o.toString();
    }

    private static TodoService.Task task(Map<String, Object> d) {
        return new TodoService.Task(str(d, "task_id"), integer(d, "task_version"), str(d, "approval_id"),
                String.valueOf(d.getOrDefault("biz_type", "")), String.valueOf(d.getOrDefault("title", "")),
                strings(d.get("candidates")), d.get("due_at") == null ? null : Instant.parse(d.get("due_at").toString()));
    }

    /** 研判结论到期：标题和到期日期（UTC 日期，读者在详情页看到按本人时区显示的完整时间）。 */
    private static Map<String, Object> expiryParams(Map<String, Object> d) {
        Map<String, Object> p = params(d, "title");
        Object until = d.get("valid_until");
        if (until != null && until.toString().length() >= 10) {
            p.put("date", until.toString().substring(0, 10));
        }
        return p;
    }

    private static Map<String, Object> params(Map<String, Object> d, String... keys) {
        Map<String, Object> p = new LinkedHashMap<>();
        for (String k : keys) {
            if (d.get(k) != null) {
                p.put(k, d.get(k).toString());
            }
        }
        return p;
    }

    private static Map<String, Object> target(String kind, String id) {
        return id == null ? null : Map.of("kind", kind, "id", id);
    }

    static String str(Map<String, Object> d, String key) {
        Object v = d.get(key);
        if (v == null) {
            throw new IllegalArgumentException("Event data missing " + key);
        }
        return v.toString();
    }

    private static int integer(Map<String, Object> d, String key) {
        Object v = d.get(key);
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v == null) {
            throw new IllegalArgumentException("Event data missing " + key);
        }
        return Integer.parseInt(v.toString());
    }

    private static List<String> strings(Object v) {
        if (v instanceof Collection<?> c) {
            return c.stream().filter(Objects::nonNull).map(Object::toString).toList();
        }
        return List.of();
    }

    private static void add(List<String> list, String v) {
        if (v != null) {
            list.add(v);
        }
    }

}
