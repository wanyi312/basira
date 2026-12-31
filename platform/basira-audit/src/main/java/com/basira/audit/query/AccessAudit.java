package com.basira.audit.query;

import com.basira.sdk.audit.AuditEvent;
import com.basira.sdk.audit.AuditEvents;
import com.basira.sdk.audit.AuditSink;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import java.util.List;
import java.util.Map;

/**
 * 对审计数据的每次查看、导出都写一条安全级别的审计记录（4.4），经本服务的 outbox 回到审计主题。
 * 这些记录只有安全管理员（查看安全审计员的操作）和其他安全审计员能看到。
 */
public class AccessAudit {

    private final AuditEvents events;
    private final AuditSink sink;

    public AccessAudit(AuditEvents events, AuditSink sink) {
        this.events = events;
        this.sink = sink;
    }

    public void record(String action, String objectType, String objectId, AuditEvent.Outcome outcome, String reason,
                       Map<String, Object> criteria) {
        BasiraContext ctx = ContextHolder.require();
        Map<String, List<Object>> changes = criteria == null ? null
                : Map.of("criteria", java.util.Arrays.asList(null, com.basira.audit.chain.Canonical.json(criteria)));
        sink.sendAsync(events.build(ctx, ctx.orgId(), action, objectType, objectId, outcome, reason, changes,
                AuditEvent.Level.SECURITY));
    }
}
