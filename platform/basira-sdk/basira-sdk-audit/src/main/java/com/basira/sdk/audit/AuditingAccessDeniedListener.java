package com.basira.sdk.audit;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.data.CrossOrgAccessListener;
import com.basira.sdk.security.AccessDeniedListener;

/** 权限拒绝、跨组织访问例外：自动发出 SECURITY 级审计事件，业务代码不需要标注。 */
public class AuditingAccessDeniedListener implements AccessDeniedListener, CrossOrgAccessListener {

    private final AuditEvents events;
    private final AuditSink sink;

    public AuditingAccessDeniedListener(AuditEvents events, AuditSink sink) {
        this.events = events;
        this.sink = sink;
    }

    @Override
    public void onDenied(BasiraContext ctx, String permission, String reason) {
        sink.sendAsync(events.build(ctx, ctx.orgId(), permission, null, null, AuditEvent.Outcome.DENIED, reason,
                null, AuditEvent.Level.SECURITY));
    }

    @Override
    public void onCrossOrgAccess(BasiraContext ctx, String method, String reason) {
        sink.sendAsync(events.build(ctx, ctx.orgId(), "sdk.cross-org:access", "method", method,
                AuditEvent.Outcome.SUCCESS, reason, null, AuditEvent.Level.SECURITY));
    }
}
