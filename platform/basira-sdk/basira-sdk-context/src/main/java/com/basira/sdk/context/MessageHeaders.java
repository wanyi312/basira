package com.basira.sdk.context;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * 消息头中的上下文字段。发送时由 SDK 写入，消费时由 SDK 恢复：消费者以服务身份执行，组织取自消息头。
 */
public final class MessageHeaders {

    public static final String EVENT_ID = "event_id";
    public static final String TRACE_ID = "trace_id";
    public static final String ORG_ID = "org_id";
    public static final String ACTOR_TYPE = "actor_type";
    public static final String ACTOR_ID = "actor_id";
    public static final String DELEGATION_GRANT_ID = "delegation_grant_id";

    private MessageHeaders() {
    }

    public static Map<String, String> fromContext(BasiraContext ctx, String eventId) {
        Map<String, String> h = new HashMap<>();
        h.put(EVENT_ID, eventId);
        putIfPresent(h, TRACE_ID, ctx.traceId());
        h.put(ORG_ID, ctx.orgId());
        h.put(ACTOR_TYPE, ctx.actorType().name());
        h.put(ACTOR_ID, ctx.actorId());
        if (ctx.delegation() != null) {
            h.put(DELEGATION_GRANT_ID, ctx.delegation().grantId());
        }
        return h;
    }

    /**
     * 消费消息时的上下文：以消费服务的身份执行，组织取自消息头，原始操作人不继承权限（只用于审计记录）。
     */
    public static BasiraContext toConsumerContext(Map<String, String> headers, String consumerService,
                                                  Set<String> servicePermissions) {
        String orgId = headers.get(ORG_ID);
        if (orgId == null || orgId.isBlank()) {
            throw new IllegalArgumentException("Message without org_id header");
        }
        return BasiraContext.service(consumerService, orgId, servicePermissions, headers.get(TRACE_ID));
    }

    private static void putIfPresent(Map<String, String> h, String k, String v) {
        if (v != null) {
            h.put(k, v);
        }
    }
}
