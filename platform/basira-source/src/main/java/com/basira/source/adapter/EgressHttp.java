package com.basira.source.adapter;

import java.net.URI;
import java.time.Duration;
import java.util.Map;

/** 适配器访问外网的唯一途径。 */
public interface EgressHttp {

    record Response(int status, Map<String, String> headers, byte[] body) {

        public String header(String name) {
            return headers.get(name.toLowerCase(java.util.Locale.ROOT));
        }
    }

    /** 对方返回 429 或 503 并给出 Retry-After。 */
    final class RateLimitedException extends RuntimeException {
        private final Duration retryAfter;

        public RateLimitedException(Duration retryAfter) {
            super("Rate limited by remote, retry after " + retryAfter);
            this.retryAfter = retryAfter;
        }

        public Duration retryAfter() {
            return retryAfter;
        }
    }

    /** 目标域名不在信源登记的出口域名中。 */
    final class EgressDeniedException extends RuntimeException {
        public EgressDeniedException(String host) {
            super("Egress to " + host + " is not registered for this source");
        }
    }

    /** GET；跟随最多 3 次重定向（每次都检查域名）。非 2xx/304 不抛异常，由适配器判断。 */
    Response get(URI uri, Map<String, String> headers);

    /**
     * POST（如第三方采集服务的同步运行接口）。同样检查域名、限速、计数；不跟随重定向；{@code timeout} 为本次请求的超时，
     * 为空时用默认值。非 2xx 不抛异常，由适配器判断；429 抛出 {@link RateLimitedException}。
     */
    default Response post(URI uri, Map<String, String> headers, byte[] body, java.time.Duration timeout) {
        throw new UnsupportedOperationException("POST is not supported by this client");
    }

    /** WebSocket 连接（流式信源）。 */
    interface WebSocketHandle {
        /** 发送一条文本消息（如订阅请求）。 */
        void send(String text);

        /** 连接断开时完成；出错时异常完成。 */
        java.util.concurrent.CompletableFuture<Void> closed();

        void close();
    }

    /**
     * 打开 WebSocket（ws/wss，同样只能连接登记的出口域名，经出口代理）。每条完整的文本消息回调一次 {@code onText}
     * （分片的消息拼接后回调，单条超过响应体上限时断开）。回调在网络线程上执行，应尽快返回。
     */
    default WebSocketHandle openWebSocket(URI uri, Map<String, String> headers, java.util.function.Consumer<String> onText) {
        throw new UnsupportedOperationException("WebSocket is not supported by this client");
    }
}
