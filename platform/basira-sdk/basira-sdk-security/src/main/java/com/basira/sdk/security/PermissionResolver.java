package com.basira.sdk.security;

import java.util.Collection;
import java.util.Set;

/** 根据角色计算权限点集合。令牌中只放角色，不放权限点。 */
public interface PermissionResolver {

    Set<String> permissionsOf(Collection<String> roleIds);
}
