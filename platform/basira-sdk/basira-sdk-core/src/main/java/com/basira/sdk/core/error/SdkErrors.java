package com.basira.sdk.core.error;

/**
 * SDK 统一使用的错误码。认证类错误码以 IAM 开头，因为它们描述的是账号权限服务签发的令牌的状态。
 */
public final class SdkErrors {

    private SdkErrors() {
    }

    public static final ErrorCode TOKEN_INVALID = ErrorCode.of("IAM-AUTH-0001", "登录已失效，请重新登录");
    public static final ErrorCode TOKEN_EXPIRED = ErrorCode.of("IAM-AUTH-0002", "登录已过期");
    public static final ErrorCode SESSION_REVOKED = ErrorCode.of("IAM-AUTH-0003", "会话已被注销");
    public static final ErrorCode AUTHZ_CHANGED = ErrorCode.of("IAM-AUTH-0006", "权限已变化，请刷新令牌");

    public static final ErrorCode PERMISSION_DENIED = ErrorCode.of("IAM-PERM-0001", "没有执行此操作的权限");
    public static final ErrorCode DELEGATION_SCOPE = ErrorCode.of("IAM-PERM-0003", "超出代管访问的授权范围");
    public static final ErrorCode DELEGATION_READ_ONLY = ErrorCode.of("IAM-PERM-0004", "代管访问为只读，不能修改数据");

    public static final ErrorCode NO_ORG_CONTEXT = ErrorCode.of("SDK-ORG-0001", "缺少组织上下文");
    public static final ErrorCode CROSS_ORG_WRITE = ErrorCode.of("SDK-ORG-0002", "不能写入其他组织的数据");
    public static final ErrorCode PUBLIC_WRITE_DENIED = ErrorCode.of("SDK-ORG-0003", "没有写入公共数据的权限");

    public static final ErrorCode VALIDATION = ErrorCode.of("SDK-VALID-0001", "参数不合法");
    public static final ErrorCode IDEMPOTENCY_KEY_REQUIRED = ErrorCode.of("SDK-VALID-0002", "写请求必须携带 Idempotency-Key");
    public static final ErrorCode NOT_FOUND = ErrorCode.of("SDK-NOTFOUND-0001", "对象不存在");
    public static final ErrorCode ILLEGAL_STATE_TRANSITION = ErrorCode.of("SDK-STATE-0001", "当前状态不允许此操作");
    public static final ErrorCode IDEMPOTENCY_IN_PROGRESS = ErrorCode.of("SDK-STATE-0002", "相同的请求正在处理中");
    public static final ErrorCode DEAD_LETTER_REPLAY_FAILED = ErrorCode.of("SDK-STATE-0003", "重放失败，消息仍未处理");
    public static final ErrorCode VERSION_CONFLICT = ErrorCode.of("SDK-CONFLICT-0001", "数据已被修改，请刷新后重试");
    public static final ErrorCode IAM_UNAVAILABLE = ErrorCode.of("SDK-UNAVAIL-0001", "账号权限服务暂时不可用，请稍后重试");
    public static final ErrorCode INTERNAL = ErrorCode.of("SDK-SYS-0001", "系统错误");
}
