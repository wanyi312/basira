package com.basira.model.provider;

/**
 * 调用提供方失败。{@code retryable=false} 表示换提供方也没有意义（如请求本身不合法）；
 * {@code countsAgainstProvider} 为真时计入熔断统计。
 */
public class ModelCallException extends RuntimeException {

    private final String code;
    private final boolean retryable;
    private final boolean countsAgainstProvider;
    private final java.time.Duration retryAfter;

    public ModelCallException(String code, String message, boolean retryable, boolean countsAgainstProvider) {
        this(code, message, retryable, countsAgainstProvider, null);
    }

    private ModelCallException(String code, String message, boolean retryable, boolean countsAgainstProvider,
                               java.time.Duration retryAfter) {
        super(message);
        this.code = code;
        this.retryable = retryable;
        this.countsAgainstProvider = countsAgainstProvider;
        this.retryAfter = retryAfter;
    }

    public static final String RATE_LIMITED = "RATE_LIMITED";
    public static final String CONTENT_REJECTED = "CONTENT_REJECTED";

    /**
     * 内容被提供方的内容审核拒绝（例如国内云服务对涉政内容的拦截）：同一提供方重试没有意义，可以换其他提供方（如内网模型）；
     * 不计入熔断，作业中也不算一次尝试（16.9）。
     */
    public static ModelCallException contentRejected(String message) {
        return new ModelCallException(CONTENT_REJECTED, message, true, false, null);
    }

    public boolean contentRejected() {
        return CONTENT_REJECTED.equals(code);
    }

    /**
     * 被限流（云服务返回 429，或达到本平台配置的每分钟请求数、令牌数上限）：换提供方或稍后重试，不计入熔断（4.5）。
     * @param retryAfter 多久后可以再试；为空表示未知
     */
    public static ModelCallException rateLimited(String message, java.time.Duration retryAfter) {
        return new ModelCallException(RATE_LIMITED, message, true, false, retryAfter);
    }

    public boolean rateLimited() {
        return RATE_LIMITED.equals(code);
    }

    public java.time.Duration retryAfter() {
        return retryAfter;
    }

    public static ModelCallException provider(String code, String message) {
        return new ModelCallException(code, message, true, true);
    }

    /** 模型输出不符合结构（4.1：重试一次后仍不符合则失败）。 */
    public static ModelCallException invalidOutput(String message) {
        return new ModelCallException("INVALID_OUTPUT", message, true, false);
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }

    public boolean countsAgainstProvider() {
        return countsAgainstProvider;
    }
}
