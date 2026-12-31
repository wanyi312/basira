package com.basira.sdk.audit;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 审计事件，结构见《账号权限服务与公共SDK详细设计》2.7 与《审计服务详细设计》1.1。
 * {@code org_id} 是被操作数据的归属组织（不一定是操作人的组织）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AuditEvent(
        @JsonProperty("audit_id") String auditId,
        @JsonProperty("occurred_at") Instant occurredAt,
        String service,
        @JsonProperty("producer_instance") String producerInstance,
        @JsonProperty("producer_seq") long producerSeq,
        @JsonProperty("trace_id") String traceId,
        Actor actor,
        @JsonProperty("delegation_grant_id") String delegationGrantId,
        @JsonProperty("org_id") String orgId,
        String action,
        AuditObject object,
        Outcome outcome,
        String reason,
        Map<String, List<Object>> changes,
        Level level) {

    public enum Outcome { SUCCESS, FAILURE, DENIED }

    public enum Level { NORMAL, SENSITIVE, SECURITY }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Actor(String type, String id, @JsonProperty("org_id") String orgId, List<String> roles,
                        String ip, @JsonProperty("user_agent") String userAgent) {
    }

    public record AuditObject(String type, String id) {
    }
}
