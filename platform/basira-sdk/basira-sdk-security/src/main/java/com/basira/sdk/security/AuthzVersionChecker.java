package com.basira.sdk.security;

/**
 * 查询账号当前的授权版本号。令牌中的 {@code authz_ver} 小于当前值，说明令牌签发后角色发生了变化，必须刷新令牌。
 * 生产实现带 60 秒缓存，并在收到 {@code iam.account.authz-changed} 事件时清除缓存。
 */
public interface AuthzVersionChecker {

    /** @return 当前版本号；账号不存在或已停用时返回 -1 */
    int currentVersion(String accountId);
}
