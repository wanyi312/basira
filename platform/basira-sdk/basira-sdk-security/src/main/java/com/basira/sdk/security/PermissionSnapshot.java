package com.basira.sdk.security;

import java.util.Map;
import java.util.Set;

/** “角色 → 权限点”映射的快照，带版本号，从账号权限服务增量拉取。 */
public record PermissionSnapshot(long version, Map<String, Set<String>> rolePermissions) {

    public PermissionSnapshot {
        rolePermissions = Map.copyOf(rolePermissions);
    }

    public static PermissionSnapshot empty() {
        return new PermissionSnapshot(0, Map.of());
    }
}
