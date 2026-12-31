package com.basira.sdk.data;

/**
 * 生成行级安全的建表脚本片段，在 Flyway 迁移脚本中使用（或照此手写）。
 * 策略与 {@link OrgDataInnerInterceptor} 的规则一致：读本组织（及 PUBLIC），写只能写本组织。
 * 使用 FORCE，表的所有者同样受约束；只有超级用户和 BYPASSRLS 角色不受约束，应用账号不得拥有这两项属性。
 */
public final class OrgRls {

    private static final String ORG = "current_setting('app.org_id', true)";
    private static final String CROSS = "current_setting('app.cross_org', true) = 'on'";

    private OrgRls() {
    }

    public static String enableSql(String table, boolean publicReadable) {
        if (!table.matches("[a-z_][a-z0-9_]*")) {
            throw new IllegalArgumentException("Bad table name: " + table);
        }
        String own = "org_id = " + ORG;
        String read = publicReadable ? "(" + own + " OR (org_id = 'PUBLIC' AND coalesce(" + ORG + ", '') <> ''))" : own;
        return String.join("\n",
                "ALTER TABLE " + table + " ENABLE ROW LEVEL SECURITY;",
                "ALTER TABLE " + table + " FORCE ROW LEVEL SECURITY;",
                "CREATE POLICY " + table + "_org_select ON " + table + " FOR SELECT USING (" + CROSS + " OR " + read + ");",
                "CREATE POLICY " + table + "_org_insert ON " + table + " FOR INSERT WITH CHECK (" + CROSS + " OR " + own + ");",
                "CREATE POLICY " + table + "_org_update ON " + table + " FOR UPDATE USING (" + CROSS + " OR " + own
                        + ") WITH CHECK (" + CROSS + " OR " + own + ");",
                "CREATE POLICY " + table + "_org_delete ON " + table + " FOR DELETE USING (" + CROSS + " OR " + own + ");");
    }
}
