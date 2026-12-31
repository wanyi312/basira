package com.basira.sdk.event;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/**
 * 统一事件结构，见《账号权限服务与公共SDK详细设计》2.6。
 *
 * @param type 形如 {@code biz.report.published}：域.对象.动作，动作用连字符
 */
public record EventEnvelope(
        @JsonProperty("event_id") String eventId,
        String type,
        @JsonProperty("schema_version") int schemaVersion,
        @JsonProperty("occurred_at") Instant occurredAt,
        String producer,
        @JsonProperty("trace_id") String traceId,
        @JsonProperty("org_id") String orgId,
        Actor actor,
        @JsonProperty("delegation_grant_id") String delegationGrantId,
        Map<String, Object> data) {

    public record Actor(String type, String id) {
    }

    public EventEnvelope {
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(orgId, "orgId");
        if (!type.matches("[a-z]+(\\.[a-z][a-z0-9-]*)+")) {
            throw new IllegalArgumentException("Malformed event type: " + type);
        }
        data = data == null ? Map.of() : data;
    }
}
