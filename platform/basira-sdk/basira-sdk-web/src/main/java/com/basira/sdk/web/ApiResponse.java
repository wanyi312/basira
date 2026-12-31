package com.basira.sdk.web;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.fasterxml.jackson.annotation.JsonProperty;

/** 统一响应：{@code {"code":"OK","message":"success","data":{...},"trace_id":"..."}}。 */
public record ApiResponse<T>(String code, String message, T data, @JsonProperty("trace_id") String traceId) {

    public static <T> ApiResponse<T> ok(T data) {
        return new ApiResponse<>("OK", "success", data, ContextHolder.current().map(BasiraContext::traceId).orElse(null));
    }
}
