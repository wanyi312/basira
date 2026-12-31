package com.basira.sdk.security;

import java.util.List;

/**
 * 服务在 {@code permissions.yml} 中声明的一个权限点，启动时注册到账号权限服务。
 *
 * @param presetRoles 预置给哪些角色（角色编码，如 SYS_ADMIN、REVIEWER）：平台角色直接授予，组织角色写入角色模板
 */
public record PermissionDeclaration(String code, String name, String scope, boolean orgGrantable, boolean sensitive,
                                    List<String> presetRoles) {

    public PermissionDeclaration(String code, String name, String scope, boolean orgGrantable, boolean sensitive) {
        this(code, name, scope, orgGrantable, sensitive, List.of());
    }

    public PermissionDeclaration {
        presetRoles = presetRoles == null ? List.of() : List.copyOf(presetRoles);
        if (!Permissions.isValid(code)) {
            throw new IllegalArgumentException("Malformed permission code: " + code);
        }
        if (!"ORG".equals(scope) && !"PLATFORM".equals(scope)) {
            throw new IllegalArgumentException("Permission scope must be ORG or PLATFORM: " + code);
        }
        if ("PLATFORM".equals(scope) && orgGrantable) {
            throw new IllegalArgumentException("PLATFORM permission cannot be org-grantable: " + code);
        }
    }
}
