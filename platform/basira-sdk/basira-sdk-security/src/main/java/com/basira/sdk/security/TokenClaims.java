package com.basira.sdk.security;

import com.basira.sdk.context.Delegation;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 令牌声明的类型化视图。声明的含义见《账号权限服务与公共SDK详细设计》1.7。
 *
 * @param acctType PLATFORM | ORG | SERVICE
 */
public record TokenClaims(
        String subject,
        String sessionId,
        String orgId,
        String orgType,
        String acctType,
        Set<String> roles,
        int authzVersion,
        Set<String> servicePermissions,
        Delegation delegation) {

    public static final String SERVICE = "SERVICE";

    public boolean isService() {
        return SERVICE.equals(acctType);
    }

    @SuppressWarnings("unchecked")
    public static TokenClaims from(Map<String, Object> c) {
        Delegation dlg = null;
        if (c.get("dlg") instanceof Map<?, ?> d) {
            Map<String, Object> scope = d.get("scope") instanceof Map<?, ?> s ? (Map<String, Object>) s : Map.of();
            dlg = new Delegation(
                    (String) d.get("grant_id"),
                    (String) d.get("home_org"),
                    !Boolean.FALSE.equals(d.get("read_only")), // 缺省按只读处理
                    toSet(scope.get("resources")),
                    toSet(scope.get("object_ids")));
        }
        Object ver = c.get("authz_ver");
        return new TokenClaims(
                (String) c.get("sub"),
                (String) c.get("sid"),
                (String) c.get("org_id"),
                (String) c.get("org_type"),
                (String) c.get("acct_type"),
                toSet(c.get("roles")),
                ver instanceof Number n ? n.intValue() : 0,
                toSet(c.get("svc_perms")),
                dlg);
    }

    private static Set<String> toSet(Object v) {
        if (v instanceof Collection<?> col) {
            return col.stream().map(String::valueOf).collect(Collectors.toUnmodifiableSet());
        }
        return v == null ? Set.of() : Set.copyOf(List.of(String.valueOf(v)));
    }
}
