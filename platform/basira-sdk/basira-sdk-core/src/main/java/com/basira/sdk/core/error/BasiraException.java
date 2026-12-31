package com.basira.sdk.core.error;

import java.util.List;
import java.util.Map;

/**
 * 所有业务异常的基类。
 *
 * <ul>
 *   <li>面向用户的文本按请求语言生成：有 {@code reasons} 时显示具体说明，否则显示错误码的文本（见 {@link ErrorMessages}）。</li>
 *   <li>{@link #getMessage()} 是中文文本，只用于日志。</li>
 *   <li>{@code details} 只写日志、不返回客户端；SYS 类错误一律只返回通用文本。</li>
 * </ul>
 * 不接受直接传入的文本，保证所有返回给用户的文字都有三种语言的翻译。
 */
public class BasiraException extends RuntimeException {

    private final ErrorCode errorCode;
    private final List<Msg> reasons;
    private final transient Map<String, Object> details;

    public BasiraException(ErrorCode errorCode) {
        this(errorCode, List.of(), Map.of(), null);
    }

    public BasiraException(ErrorCode errorCode, Map<String, Object> details) {
        this(errorCode, List.of(), details, null);
    }

    public BasiraException(ErrorCode errorCode, Msg reason) {
        this(errorCode, List.of(reason), Map.of(), null);
    }

    public BasiraException(ErrorCode errorCode, Msg reason, Map<String, Object> details) {
        this(errorCode, List.of(reason), details, null);
    }

    public BasiraException(ErrorCode errorCode, List<Msg> reasons, Map<String, Object> details, Throwable cause) {
        super(ErrorMessages.shared().describe(errorCode, reasons, ErrorMessages.ZH), cause);
        this.errorCode = errorCode;
        this.reasons = reasons == null ? List.of() : List.copyOf(reasons);
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public ErrorCode errorCode() {
        return errorCode;
    }

    public List<Msg> reasons() {
        return reasons;
    }

    public Map<String, Object> details() {
        return details;
    }

    /** 按语言（{@code zh}、{@code en}、{@code ar}）生成面向用户的文本。 */
    public String localizedMessage(String lang) {
        return ErrorMessages.shared().describe(errorCode, reasons, lang);
    }
}
