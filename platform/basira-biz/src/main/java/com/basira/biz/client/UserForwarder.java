package com.basira.biz.client;

import com.basira.biz.domain.BizErrors;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 工作台的读请求以**用户本人的令牌**转发给下游服务（第 8 章），下游按用户身份做权限检查和组织隔离；
 * 下游的响应（含错误码）原样返回。
 */
public class UserForwarder {

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public ResponseEntity<byte[]> forward(String baseUri, String method, String path, byte[] body, Duration timeout) {
        HttpServletRequest req = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        return send(baseUri, method, path + (req.getQueryString() == null ? "" : "?" + req.getQueryString()), body, timeout, true);
    }

    /**
     * 以用户令牌调用下游（一个请求内可能调用多次）：不附加当前请求的查询串（{@code pathAndQuery} 由调用方给出），
     * 也不转发 Idempotency-Key（同一个键不能用于多个不同的下游请求）。
     */
    public ResponseEntity<byte[]> send(String baseUri, String method, String pathAndQuery, byte[] body, Duration timeout) {
        return send(baseUri, method, pathAndQuery, body, timeout, false);
    }

    private ResponseEntity<byte[]> send(String baseUri, String method, String pathAndQuery, byte[] body, Duration timeout, boolean passKey) {
        HttpServletRequest req = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        String path = pathAndQuery;
        String auth = req.getHeader("Authorization");
        URI uri = URI.create((baseUri.endsWith("/") ? baseUri.substring(0, baseUri.length() - 1) : baseUri) + pathAndQuery);
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout).header("Accept", "application/json");
        if (auth != null) {
            b.header("Authorization", auth);
        }
        for (String h : passKey ? List.of("Accept-Language", "Idempotency-Key") : List.of("Accept-Language")) {
            if (req.getHeader(h) != null) {
                b.header(h, req.getHeader(h));
            }
        }
        BasiraContext ctx = ContextHolder.current().orElse(null);
        if (ctx != null && ctx.traceId() != null) {
            b.header("X-Trace-Id", ctx.traceId());
        }
        if (body != null) {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        try {
            HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            return ResponseEntity.status(r.statusCode())
                    .header("Content-Type", r.headers().firstValue("Content-Type").orElse("application/json"))
                    .body(r.body());
        } catch (IOException e) {
            throw new BasiraException(BizErrors.DEPENDENCY, List.of(), Map.of("path", path), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BasiraException(BizErrors.DEPENDENCY, List.of(), Map.of("path", path), e);
        }
    }

    /**
     * 流式转发（问答、报告起草的 SSE）：以用户本人的令牌调用下游，下游返回 {@code text/event-stream} 时逐块写回并立即刷新；
     * 其他响应（校验失败、无权限、配额用尽等错误）原样返回。
     */
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> stream(String baseUri, String path,
                                                                                                          byte[] body, Duration timeout) {
        return stream(baseUri, path, body, timeout, null);
    }

    /**
     * 流式转发，同时把每个 SSE 事件（事件名、数据）交给 {@code onEvent}（如 AI 研判在 {@code done} 时保存结果）。
     * {@code onEvent} 在写回线程中执行，出错时只记录日志，不影响转发。
     */
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> stream(
            String baseUri, String path, byte[] body, Duration timeout, java.util.function.BiConsumer<String, String> onEvent) {
        HttpServletRequest req = ((ServletRequestAttributes) RequestContextHolder.currentRequestAttributes()).getRequest();
        URI uri = URI.create((baseUri.endsWith("/") ? baseUri.substring(0, baseUri.length() - 1) : baseUri) + path);
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout).header("Accept", "text/event-stream, application/json")
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (req.getHeader("Authorization") != null) {
            b.header("Authorization", req.getHeader("Authorization"));
        }
        if (req.getHeader("Accept-Language") != null) {
            b.header("Accept-Language", req.getHeader("Accept-Language"));
        }
        BasiraContext ctx = ContextHolder.current().orElse(null);
        if (ctx != null && ctx.traceId() != null) {
            b.header("X-Trace-Id", ctx.traceId());
        }
        try {
            HttpResponse<java.io.InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            String type = r.headers().firstValue("Content-Type").orElse("application/json");
            java.io.InputStream in = r.body();
            return ResponseEntity.status(r.statusCode()).header("Content-Type", type).header("Cache-Control", "no-cache")
                    .header("X-Accel-Buffering", "no")
                    .body(out -> {
                        SseTee tee = onEvent == null || !type.startsWith("text/event-stream") ? null : new SseTee(onEvent);
                        try (in) {
                            byte[] buf = new byte[4096];
                            int n;
                            while ((n = in.read(buf)) > 0) {
                                out.write(buf, 0, n);
                                out.flush();
                                if (tee != null) {
                                    tee.feed(buf, n);
                                }
                            }
                        }
                    });
        } catch (IOException e) {
            throw new BasiraException(BizErrors.DEPENDENCY, List.of(), Map.of("path", path), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BasiraException(BizErrors.DEPENDENCY, List.of(), Map.of("path", path), e);
        }
    }

    /** 从字节流中切出 SSE 事件（按空行分隔，{@code event:} 和 {@code data:} 行）。 */
    static final class SseTee {
        private final java.util.function.BiConsumer<String, String> onEvent;
        private final java.io.ByteArrayOutputStream line = new java.io.ByteArrayOutputStream();
        private String event = "message";
        private final StringBuilder data = new StringBuilder();

        SseTee(java.util.function.BiConsumer<String, String> onEvent) {
            this.onEvent = onEvent;
        }

        void feed(byte[] buf, int n) {
            for (int i = 0; i < n; i++) {
                byte b = buf[i];
                if (b == '\n') {
                    String l = line.toString(java.nio.charset.StandardCharsets.UTF_8);
                    line.reset();
                    if (l.endsWith("\r")) {
                        l = l.substring(0, l.length() - 1);
                    }
                    if (l.isEmpty()) {
                        if (!data.isEmpty()) {
                            try {
                                onEvent.accept(event, data.toString());
                            } catch (RuntimeException e) {
                                org.slf4j.LoggerFactory.getLogger(UserForwarder.class).warn("SSE event handler failed: {}", e.toString());
                            }
                        }
                        event = "message";
                        data.setLength(0);
                    } else if (l.startsWith("event:")) {
                        event = l.substring(6).strip();
                    } else if (l.startsWith("data:")) {
                        data.append(data.isEmpty() ? "" : "\n").append(l.substring(5).startsWith(" ") ? l.substring(6) : l.substring(5));
                    }
                } else {
                    line.write(b);
                }
            }
        }
    }
}
