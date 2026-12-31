package com.basira.sdk.context;

import java.util.Set;

/**
 * 代管访问信息，来自令牌的 {@code dlg} 声明。
 *
 * @param grantId   授权 ID
 * @param homeOrg   申请人原来所属的组织（PLATFORM）
 * @param readOnly  是否只读
 * @param resources 允许访问的资源类型（权限点中的“资源”一段），为空表示不限
 * @param objectIds 允许访问的具体对象 ID，为空表示不限
 */
public record Delegation(String grantId, String homeOrg, boolean readOnly, Set<String> resources, Set<String> objectIds) {

    public Delegation {
        resources = resources == null ? Set.of() : Set.copyOf(resources);
        objectIds = objectIds == null ? Set.of() : Set.copyOf(objectIds);
    }

    public boolean allowsResource(String resource) {
        return resources.isEmpty() || resources.contains(resource);
    }
}
