package com.basira.iam.auth;

import com.basira.iam.account.Account;
import com.basira.sdk.audit.AuditEvent;
import com.basira.sdk.audit.AuditEvents;
import com.basira.sdk.audit.AuditSink;
import com.basira.sdk.context.ActorType;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.id.Ids;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 登录类事件的审计。登录接口没有令牌（没有请求上下文），以被登录的账号作为操作人。
 * 统一使用独立事务写入：登录失败抛异常回滚业务事务时，审计记录仍然保留。
 */
@Component
public class IamAudit {

    private final AuditEvents events;
    private final AuditSink sink;

    public IamAudit(AuditEvents events, AuditSink sink) {
        this.events = events;
        this.sink = sink;
    }

    /** 与 {@link #auth} 相同，但写入 outbox（与当前事务一起提交），用于一次性命令：进程随即退出也不会丢失。 */
    public void authDurable(Account a, String employeeNo, String action, AuditEvent.Outcome outcome, String reason, String ip) {
        send(a, employeeNo, action, outcome, reason, ip, true);
    }

    public void auth(Account a, String employeeNo, String action, AuditEvent.Outcome outcome, String reason, String ip) {
        send(a, employeeNo, action, outcome, reason, ip, false);
    }

    private void send(Account a, String employeeNo, String action, AuditEvent.Outcome outcome, String reason, String ip,
                      boolean durable) {
        // 操作人始终是被登录的账号（公开接口上的上下文是系统上下文，只取其 trace_id）
        String trace = ContextHolder.current().map(BasiraContext::traceId).orElseGet(Ids::ulid);
        BasiraContext ctx = (new BasiraContext(trace, ActorType.USER,
                a == null ? "unknown" : a.id(), a == null ? "PLATFORM" : a.orgId(),
                BasiraContext.orgTypeOf(a == null ? "PLATFORM" : a.orgId()), Set.of(), Set.of(), null, null, ip));
        AuditEvent ev = events.build(ctx, a == null ? "PLATFORM" : a.orgId(), action, "account",
                a == null ? employeeNo : a.id(), outcome, reason, null, AuditEvent.Level.SECURITY);
        if (durable) {
            sink.sendInTransaction(ev);
        } else {
            sink.sendAsync(ev);
        }
    }
}
