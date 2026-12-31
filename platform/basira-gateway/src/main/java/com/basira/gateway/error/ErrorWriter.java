package com.basira.gateway.error;

import com.basira.gateway.filter.Exchanges;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.basira.sdk.core.error.ErrorCode;
import com.basira.sdk.core.error.ErrorMessages;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/** 以统一响应结构写出网关错误，文本按 Accept-Language 选择语言。 */
public final class ErrorWriter {

    private static final ObjectMapper JSON = new ObjectMapper();

    private ErrorWriter() {
    }

    public static Mono<Void> write(ServerWebExchange exchange, ErrorCode code) {
        return write(exchange, code, GatewayErrors.status(code));
    }

    /** 限流时附带 Retry-After（秒）。 */
    public static Mono<Void> tooMany(ServerWebExchange exchange, ErrorCode code, long retryAfterSeconds) {
        exchange.getResponse().getHeaders().set("Retry-After", Long.toString(Math.max(1, retryAfterSeconds)));
        return write(exchange, code);
    }

    public static Mono<Void> write(ServerWebExchange exchange, ErrorCode code, int status) {
        ServerHttpResponse resp = exchange.getResponse();
        if (resp.isCommitted()) {
            return Mono.empty();
        }
        com.basira.gateway.audit.GatewayMetrics.rejected(code.code());
        String lang = ErrorMessages.resolveLanguage(exchange.getRequest().getHeaders().getFirst("Accept-Language"));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code.code());
        body.put("message", ErrorMessages.shared().message(code, lang));
        body.put("data", null);
        body.put("trace_id", Exchanges.traceId(exchange));
        byte[] bytes;
        try {
            bytes = JSON.writeValueAsBytes(body);
        } catch (Exception e) {
            bytes = ("{\"code\":\"" + code.code() + "\"}").getBytes(StandardCharsets.UTF_8);
        }
        resp.setStatusCode(HttpStatus.valueOf(status));
        resp.getHeaders().setContentType(MediaType.APPLICATION_JSON);
        resp.getHeaders().setContentLength(bytes.length);
        return resp.writeWith(Mono.just(resp.bufferFactory().wrap(bytes)));
    }
}
