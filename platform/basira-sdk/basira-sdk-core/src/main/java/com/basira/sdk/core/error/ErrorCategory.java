package com.basira.sdk.core.error;

/**
 * 错误类别，决定 HTTP 状态码。错误码格式为 {@code <服务>-<类别>-<四位编号>}，例如 {@code IAM-AUTH-0001}。
 */
public enum ErrorCategory {
    AUTH(401),
    PERM(403),
    ORG(403),
    VALID(400),
    NOTFOUND(404),
    STATE(409),
    CONFLICT(409),
    LIMIT(429),
    UNAVAIL(503),
    SYS(500);

    private final int httpStatus;

    ErrorCategory(int httpStatus) {
        this.httpStatus = httpStatus;
    }

    public int httpStatus() {
        return httpStatus;
    }
}
