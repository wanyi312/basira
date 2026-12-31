package com.basira.sdk.iamclient;

/** 调用账号权限服务失败：网络错误、超时，或返回了非 OK 的响应。 */
public class IamClientException extends RuntimeException {

    private final int httpStatus;
    private final String code;

    public IamClientException(String message, int httpStatus, String code, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    /** @return HTTP 状态码；网络错误时为 0 */
    public int httpStatus() {
        return httpStatus;
    }

    /** @return 响应中的错误码；网络错误时为 null */
    public String code() {
        return code;
    }

    public boolean isUnauthorized() {
        return httpStatus == 401;
    }
}
