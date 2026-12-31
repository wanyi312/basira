package com.basira.sdk.audit;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.id.Ids;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 构建审计事件，并为本实例的事件编连续序号（{@code producer_seq}），审计服务据此发现丢失。
 * 一个服务实例只能有一个本对象。
 */
public class AuditEvents {

    private final String service;
    private final String instance;
    private final AtomicLong seq = new AtomicLong();
    private final Clock clock;

    public AuditEvents(String service, Clock clock) {
        this.service = service;
        this.instance = service + "/" + UUID.randomUUID().toString().substring(0, 8);
        this.clock = clock;
    }

    public AuditEvent build(BasiraContext ctx, String orgId, String action, String objectType, String objectId,
                            AuditEvent.Outcome outcome, String reason, Map<String, List<Object>> changes,
                            AuditEvent.Level level) {
        AuditEvent.Actor actor = new AuditEvent.Actor(ctx.actorType().name(), ctx.actorId(),
                ctx.delegation() != null ? ctx.delegation().homeOrg() : ctx.orgId(),
                List.copyOf(ctx.roles()), ctx.clientIp(), null);
        return new AuditEvent(Ids.ulid(), clock.instant(), service, instance, seq.incrementAndGet(), ctx.traceId(),
                actor, ctx.delegation() == null ? null : ctx.delegation().grantId(), orgId, action,
                objectType == null || objectType.isEmpty() ? null : new AuditEvent.AuditObject(objectType, objectId),
                outcome, reason, changes, level);
    }

    public String instance() {
        return instance;
    }
}
