package com.basira.sdk.core.error;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 错误码。{@code code} 形如 {@code IAM-AUTH-0001}，类别从中间一段解析，构造时校验格式，拼错的错误码在类加载时就会失败。
 *
 * @param code    错误码
 * @param message 默认提示信息（面向用户，不含内部细节）
 */
public record ErrorCode(String code, String message) {

    private static final Pattern FORMAT = Pattern.compile("[A-Z]{2,8}-([A-Z]+)-\\d{4}");

    public ErrorCode {
        Objects.requireNonNull(code, "code");
        Objects.requireNonNull(message, "message");
        var m = FORMAT.matcher(code);
        if (!m.matches()) {
            throw new IllegalArgumentException("Malformed error code: " + code);
        }
        ErrorCategory.valueOf(m.group(1)); // 未知类别直接失败
    }

    public static ErrorCode of(String code, String message) {
        return new ErrorCode(code, message);
    }

    public ErrorCategory category() {
        return ErrorCategory.valueOf(code.split("-")[1]);
    }

    public int httpStatus() {
        return category().httpStatus();
    }
}
