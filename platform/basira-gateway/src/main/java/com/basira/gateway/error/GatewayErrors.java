package com.basira.gateway.error;

import com.basira.sdk.core.error.ErrorCode;

/** 网关自己产生的错误，见《API网关详细设计》第 6 章。三种语言的文本在 META-INF/basira/messages_*.properties。 */
public final class GatewayErrors {

    private GatewayErrors() {
    }

    public static final ErrorCode TOKEN_INVALID = ErrorCode.of("GW-AUTH-0001", "登录已失效，请重新登录");
    public static final ErrorCode TOKEN_EXPIRED = ErrorCode.of("GW-AUTH-0002", "登录已过期");
    public static final ErrorCode SERVICE_TOKEN = ErrorCode.of("GW-AUTH-0003", "不接受此类令牌，请重新登录");
    public static final ErrorCode SESSION_REVOKED = ErrorCode.of("GW-AUTH-0004", "会话已结束，请重新登录");

    public static final ErrorCode ADMIN_IP_DENIED = ErrorCode.of("GW-PERM-0001", "当前网络不允许访问管理功能");
    public static final ErrorCode ADMIN_ROLE_REQUIRED = ErrorCode.of("GW-PERM-0002", "没有访问管理功能的权限");
    public static final ErrorCode CSRF = ErrorCode.of("GW-PERM-0003", "请求来源不受信任，请重新登录");

    public static final ErrorCode NOT_FOUND = ErrorCode.of("GW-NOTFOUND-0001", "接口不存在");

    public static final ErrorCode RATE_LIMITED = ErrorCode.of("GW-LIMIT-0001", "请求过于频繁，请稍后再试");
    public static final ErrorCode ORG_RATE_LIMITED = ErrorCode.of("GW-LIMIT-0002", "本组织的请求过于频繁，请稍后再试");
    public static final ErrorCode COSTLY_RATE_LIMITED = ErrorCode.of("GW-LIMIT-0003", "此类操作过于频繁，请稍后再试");

    /** 以下四个错误码的 HTTP 状态与类别默认值不同，见 {@link #status}。 */
    public static final ErrorCode BAD_UPSTREAM = ErrorCode.of("GW-SYS-0001", "服务返回了无法处理的结果");
    public static final ErrorCode UPSTREAM_UNAVAILABLE = ErrorCode.of("GW-SYS-0002", "该功能暂时不可用，请稍后再试");
    public static final ErrorCode STORE_UNAVAILABLE = ErrorCode.of("GW-SYS-0003", "系统维护中，请稍后再试");
    public static final ErrorCode UPSTREAM_TIMEOUT = ErrorCode.of("GW-SYS-0004", "服务响应超时，请稍后再试");

    public static int status(ErrorCode code) {
        if (code == BAD_UPSTREAM) {
            return 502;
        }
        if (code == UPSTREAM_UNAVAILABLE || code == STORE_UNAVAILABLE) {
            return 503;
        }
        if (code == UPSTREAM_TIMEOUT) {
            return 504;
        }
        return code.httpStatus();
    }
}
