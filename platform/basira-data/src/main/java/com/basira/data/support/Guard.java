package com.basira.data.support;

import com.basira.data.domain.DataErrors;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.OrgType;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;

/**
 * 写入规则（《数据知识服务详细设计》5.1）：权限点由控制器上的 {@code @RequirePermission} 检查；这里补充与组织有关的两条：
 * 平台组织没有业务数据；写 PUBLIC 归属的数据还要有 {@code data.public:write}。
 */
public final class Guard {

    public static final String PUBLIC_WRITE = "data.public:write";

    private Guard() {
    }

    /** 当前组织必须是业务组织或 PUBLIC。 */
    public static BasiraContext dataOrg() {
        BasiraContext ctx = ContextHolder.require();
        if (ctx.orgType() == OrgType.PLATFORM) {
            throw new BasiraException(DataErrors.ORG_NOT_ALLOWED);
        }
        return ctx;
    }

    private static volatile java.util.Set<String> archived = java.util.Set.of();

    public static void setArchived(java.util.Set<String> orgs) {
        archived = java.util.Set.copyOf(orgs);
    }

    public static synchronized void archived(String orgId) {
        java.util.Set<String> s = new java.util.HashSet<>(archived);
        s.add(orgId);
        archived = java.util.Set.copyOf(s);
    }

    /** 写入当前组织的数据。已归档的组织只读。 */
    public static BasiraContext write() {
        BasiraContext ctx = dataOrg();
        if (archived.contains(ctx.orgId())) {
            throw new BasiraException(DataErrors.ORG_ARCHIVED);
        }
        if (ctx.orgType() == OrgType.PUBLIC && !ctx.hasPermission(PUBLIC_WRITE)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        return ctx;
    }

    public static boolean isPublic(BasiraContext ctx) {
        return ctx.orgType() == OrgType.PUBLIC;
    }
}
