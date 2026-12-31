package com.basira.sdk.security;

/** 查询会话是否已被注销（退出、强制下线、账号停用）。生产实现查 Redis 黑名单。 */
public interface SessionRevocationChecker {

    boolean isRevoked(String sessionId);
}
