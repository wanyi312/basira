package com.basira.iam.domain;

/** 由模板生成的组织预置角色编码。 */
public final class OrgRoleCode {

    public static final String ORG_ADMIN = "ORG_ADMIN";
    public static final String REVIEWER = "REVIEWER";
    public static final String MEMBER = "MEMBER";

    /** 公共数据组织及其唯一的角色（内置，由安装脚本写入）。 */
    public static final String PUBLIC_ORG = "PUBLIC";
    public static final String PUBLIC_CURATOR = "PUBLIC_CURATOR";
    public static final String PUBLIC_CURATOR_ROLE_ID = PUBLIC_ORG + ":" + PUBLIC_CURATOR;

    private OrgRoleCode() {
    }

    /** 组织角色 ID 的约定：{@code <组织ID>:<角色编码>}，例如 {@code ORG-01J…:REVIEWER}。 */
    public static String roleId(String orgId, String code) {
        return orgId + ":" + code;
    }
}
