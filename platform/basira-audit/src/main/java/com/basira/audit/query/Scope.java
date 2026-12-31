package com.basira.audit.query;

import com.basira.sdk.context.BasiraContext;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 查看范围（第 4 章），由调用人的权限点确定，在每条查询上追加为 SQL 条件：
 * <ul>
 *   <li>{@code audit.log:read-platform}（安全审计员）：全部记录，但不含本人的操作；</li>
 *   <li>{@code audit.log:read-auditor}（安全管理员）：只有安全审计员的操作；</li>
 *   <li>{@code audit.log:read-org}（组织管理员）：本组织的数据，以及本组织账号的操作。</li>
 * </ul>
 * 多个权限点同时具备时取并集。系统管理员没有任何查看权限。
 */
public record Scope(String self, boolean platform, boolean auditorOnly, String org) {

    public static final String READ_PLATFORM = "audit.log:read-platform";
    public static final String READ_AUDITOR = "audit.log:read-auditor";
    public static final String READ_ORG = "audit.log:read-org";

    public static Scope of(BasiraContext ctx) {
        boolean orgAdmin = ctx.hasPermission(READ_ORG) && ctx.delegation() == null;
        return new Scope(ctx.actorId(), ctx.hasPermission(READ_PLATFORM), ctx.hasPermission(READ_AUDITOR),
                orgAdmin ? ctx.orgId() : null);
    }

    public boolean empty() {
        return !platform && !auditorOnly && org == null;
    }

    /** 追加到 WHERE 的条件（带括号）；参数追加到 {@code args}。 */
    public String sql(List<Object> args) {
        List<String> parts = new ArrayList<>();
        if (platform) {
            parts.add("actor_id <> ?");
            args.add(self);
        }
        if (auditorOnly) {
            parts.add("actor_admin_type = 'SEC_AUDITOR'");
        }
        if (org != null) {
            parts.add("(org_id = ? OR actor_org_id = ?)");
            args.add(org);
            args.add(org);
        }
        return parts.isEmpty() ? "(false)" : "(" + String.join(" OR ", parts) + ")";
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("self", self);
        m.put("platform", platform);
        m.put("auditor_only", auditorOnly);
        m.put("org", org);
        return m;
    }

    public static Scope fromMap(Map<String, Object> m) {
        return new Scope((String) m.get("self"), Boolean.TRUE.equals(m.get("platform")),
                Boolean.TRUE.equals(m.get("auditor_only")), (String) m.get("org"));
    }
}
