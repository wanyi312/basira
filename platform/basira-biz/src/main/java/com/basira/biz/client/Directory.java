package com.basira.biz.client;

import com.basira.sdk.iamclient.IamClient;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import java.util.Collection;
import java.util.List;

/** 账号权限服务的账号查询：审批候选人、审批人复核（不缓存，每次取最新的角色和状态）。 */
public class Directory {

    private final IamClient iam;
    private final ServiceTokenProvider tokens;

    public Directory(IamClient iam, ServiceTokenProvider tokens) {
        this.iam = iam;
        this.tokens = tokens;
    }

    /** 组织中持有某角色、状态正常的账号。 */
    public List<IamClient.AccountInfo> withRole(String orgId, String roleCode) {
        return tokens.call(t -> iam.accounts(orgId, roleCode, t));
    }

    /** 组织中持有某角色、并（经任一角色）持有全部 {@code permissions}、状态正常的账号。 */
    public List<IamClient.AccountInfo> withRole(String orgId, String roleCode, Collection<String> permissions) {
        return tokens.call(t -> iam.accounts(orgId, roleCode, permissions, t));
    }

    /** 组织角色（{@code orgId} 为空时为角色模板）的状态、权限点和持有人数。 */
    public List<IamClient.RoleInfo> roles(String orgId, Collection<String> codes) {
        return tokens.call(t -> iam.roles(orgId, codes, t));
    }

    public List<IamClient.AccountInfo> byIds(Collection<String> ids) {
        return tokens.call(t -> iam.accountsByIds(ids, t));
    }

    /** 状态正常的租户组织 ID（跨组织交付校验目标组织）。 */
    public java.util.Set<String> activeTenantOrgs() {
        return tokens.call(t -> iam.orgs(t)).stream().filter(o -> "TENANT".equals(o.type())).map(IamClient.OrgInfo::id)
                .collect(java.util.stream.Collectors.toSet());
    }

    public String displayName(String accountId) {
        return byIds(List.of(accountId)).stream().findFirst().map(IamClient.AccountInfo::displayName).orElse(null);
    }
}
