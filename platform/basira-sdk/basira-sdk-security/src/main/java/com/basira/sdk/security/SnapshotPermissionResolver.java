package com.basira.sdk.security;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;
import java.util.function.LongFunction;

/**
 * 基于本地快照计算权限。{@link #refresh()} 由定时任务和 {@code iam.permission.snapshot-changed} 事件触发。
 * 未知角色不产生任何权限（fail closed）。
 */
public final class SnapshotPermissionResolver implements PermissionResolver {

    private final LongFunction<PermissionSnapshot> source;
    private volatile PermissionSnapshot snapshot = PermissionSnapshot.empty();

    /** @param source 参数为本地版本号，返回不低于该版本的完整快照 */
    public SnapshotPermissionResolver(LongFunction<PermissionSnapshot> source) {
        this.source = source;
    }

    public synchronized void refresh() {
        PermissionSnapshot fresh = source.apply(snapshot.version());
        if (fresh != null && fresh.version() >= snapshot.version()) {
            snapshot = fresh;
        }
    }

    public long version() {
        return snapshot.version();
    }

    @Override
    public Set<String> permissionsOf(Collection<String> roleIds) {
        Set<String> result = new HashSet<>();
        PermissionSnapshot s = snapshot;
        for (String role : roleIds) {
            result.addAll(s.rolePermissions().getOrDefault(role, Set.of()));
        }
        return result;
    }
}
