package com.basira.sdk.context;

/**
 * 管理操作的“原因”：前端在确认框中填写，经请求头 {@code X-Operation-Reason}（URL 编码）带到服务端，
 * 由 Web 过滤器放进当前线程，审计切面记入成功事件的 reason 字段（评审 Z22）。
 */
public final class OperationReason {

    public static final String HEADER = "X-Operation-Reason";
    public static final int MAX_CHARS = 2000;

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private OperationReason() {
    }

    public static String current() {
        return CURRENT.get();
    }

    public static void set(String reason) {
        if (reason == null || reason.isBlank()) {
            CURRENT.remove();
        } else {
            String r = reason.strip();
            CURRENT.set(r.length() > MAX_CHARS ? r.substring(0, MAX_CHARS) : r);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }
}
