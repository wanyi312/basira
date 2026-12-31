package com.basira.gateway.route;

/** 路由分组，见《API网关详细设计》第 2 章。 */
public enum RouteGroup {
    /** 不需要令牌。 */
    PUBLIC,
    /** 分析工作台使用，需要令牌。 */
    WORKBENCH,
    /** 管理台使用，需要令牌，另做 IP 白名单和角色检查。 */
    ADMIN
}
