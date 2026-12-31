package com.basira.sdk.context;

import java.util.Objects;
import java.util.Set;

/**
 * 请求上下文：谁（actor）、以哪个组织的身份（orgId）、拥有哪些权限。
 * {@code permissions} 由 SDK 根据角色计算，从不直接取自令牌或请求参数。
 */
public record BasiraContext(
        String traceId,
        ActorType actorType,
        String actorId,
        String orgId,
        OrgType orgType,
        Set<String> roles,
        Set<String> permissions,
        Delegation delegation,
        String sessionId,
        String clientIp) {

    public BasiraContext {
        Objects.requireNonNull(actorType, "actorType");
        Objects.requireNonNull(actorId, "actorId");
        Objects.requireNonNull(orgId, "orgId");
        Objects.requireNonNull(orgType, "orgType");
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
    }

    public boolean hasPermission(String code) {
        return permissions.contains(code);
    }

    public boolean isDelegated() {
        return delegation != null;
    }

    public boolean isReadOnly() {
        return delegation != null && delegation.readOnly();
    }

    public boolean isService() {
        return actorType == ActorType.SERVICE;
    }

    /** 以服务身份、在指定组织下执行（消息消费、定时任务）。 */
    public static BasiraContext service(String serviceName, String orgId, Set<String> permissions, String traceId) {
        return new BasiraContext(traceId, ActorType.SERVICE, serviceName, orgId, orgTypeOf(orgId),
                Set.of(), permissions, null, null, null);
    }

    public BasiraContext withTraceId(String newTraceId) {
        return new BasiraContext(newTraceId, actorType, actorId, orgId, orgType, roles, permissions, delegation,
                sessionId, clientIp);
    }

    public static OrgType orgTypeOf(String orgId) {
        if (Orgs.PLATFORM.equals(orgId)) {
            return OrgType.PLATFORM;
        }
        return Orgs.PUBLIC.equals(orgId) ? OrgType.PUBLIC : OrgType.TENANT;
    }
}
