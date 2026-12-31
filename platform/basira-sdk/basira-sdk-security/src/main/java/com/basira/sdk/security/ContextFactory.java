package com.basira.sdk.security;

import com.basira.sdk.context.ActorType;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.OrgType;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import java.util.Map;

/**
 * 由已校验的令牌声明构建请求上下文，并做两项有状态的检查：会话是否已注销、授权版本是否过期。
 */
public class ContextFactory {

    private final SessionRevocationChecker revocation;
    private final AuthzVersionChecker authzVersions;
    private final PermissionResolver permissions;

    public ContextFactory(SessionRevocationChecker revocation, AuthzVersionChecker authzVersions,
                          PermissionResolver permissions) {
        this.revocation = revocation;
        this.authzVersions = authzVersions;
        this.permissions = permissions;
    }

    /**
     * @param serviceOrgHeader 服务令牌通过请求头指定的组织；用户令牌忽略此参数（用户不能自选组织）
     */
    public BasiraContext build(Map<String, Object> verifiedClaims, String traceId, String clientIp,
                               String serviceOrgHeader) {
        TokenClaims c = TokenClaims.from(verifiedClaims);
        if (c.subject() == null) {
            throw new BasiraException(SdkErrors.TOKEN_INVALID);
        }
        if (c.isService()) {
            String org = serviceOrgHeader == null || serviceOrgHeader.isBlank() ? Orgs.PLATFORM : serviceOrgHeader;
            return new BasiraContext(traceId, ActorType.SERVICE, c.subject(), org, BasiraContext.orgTypeOf(org),
                    java.util.Set.of(), c.servicePermissions(), null, null, clientIp);
        }
        if (c.orgId() == null || c.sessionId() == null) {
            throw new BasiraException(SdkErrors.TOKEN_INVALID);
        }
        if (revocation.isRevoked(c.sessionId())) {
            throw new BasiraException(SdkErrors.SESSION_REVOKED);
        }
        int current = authzVersions.currentVersion(c.subject());
        if (current < 0) {
            throw new BasiraException(SdkErrors.SESSION_REVOKED);
        }
        if (c.authzVersion() < current) {
            throw new BasiraException(SdkErrors.AUTHZ_CHANGED);
        }
        OrgType orgType = BasiraContext.orgTypeOf(c.orgId());
        return new BasiraContext(traceId, ActorType.USER, c.subject(), c.orgId(), orgType, c.roles(),
                permissions.permissionsOf(c.roles()), c.delegation(), c.sessionId(), clientIp);
    }
}
