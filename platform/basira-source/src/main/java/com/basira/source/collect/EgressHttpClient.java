package com.basira.source.collect;

import com.basira.source.adapter.EgressHttp;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一个信源一轮采集使用的 HTTP 客户端：
 * <ul>
 *   <li>只能访问信源登记的出口域名（含子域名），重定向的每一跳都检查（出口代理是第二道防线）；</li>
 *   <li>按信源的每分钟请求数限速（{@link RateLimiter}，跨轮次共享）；</li>
 *   <li>统计调用次数（按次计费信源的每日上限）和最后一次 HTTP 状态；</li>
 *   <li>429、503 带 Retry-After 时抛出 {@link EgressHttp.RateLimitedException}；</li>
 *   <li>响应体超过上限时中止。</li>
 * </ul>
 */
public class EgressHttpClient implements EgressHttp {

    private static final int MAX_REDIRECTS = 3;

    private final HttpClient http;
    private final List<String> allowedDomains;
    private final RateLimiter limiter;
    private final Duration requestTimeout;
    private final int maxBytes;
    private final Clock clock;
    private final AtomicInteger calls = new AtomicInteger();
    private volatile Integer lastStatus;

    public EgressHttpClient(HttpClient http, List<String> allowedDomains, RateLimiter limiter, Duration requestTimeout,
                            int maxBytes, Clock clock) {
        this.http = http;
        this.allowedDomains = allowedDomains.stream().map(d -> d.toLowerCase(Locale.ROOT)).toList();
        this.limiter = limiter;
        this.requestTimeout = requestTimeout;
        this.maxBytes = maxBytes;
        this.clock = clock;
    }

    public int calls() {
        return calls.get();
    }

    public Integer lastStatus() {
        return lastStatus;
    }

    /** 域名是否在登记的出口域名中：完全相同，或是其子域名。 */
    public static boolean allowed(String host, List<String> domains) {
        if (host == null) {
            return false;
        }
        String h = host.toLowerCase(Locale.ROOT);
        return domains.stream().anyMatch(d -> h.equals(d) || h.endsWith("." + d));
    }

    @Override
    public Response get(URI uri, Map<String, String> headers) {
        URI current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            String scheme = current.getScheme() == null ? "" : current.getScheme().toLowerCase(Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https")) {
                throw new EgressDeniedException(String.valueOf(current));
            }
            if (!allowed(current.getHost(), allowedDomains)) {
                throw new EgressDeniedException(current.getHost());
            }
            limiter.acquire();
            calls.incrementAndGet();
            HttpRequest.Builder b = HttpRequest.newBuilder(current).timeout(requestTimeout).GET()
                    .header("User-Agent", "basira-source/1.0");
            headers.forEach(b::header);
            HttpResponse<InputStream> r;
            try {
                r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted", e);
            }
            lastStatus = r.statusCode();
            Map<String, String> h = new HashMap<>();
            r.headers().map().forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), v.isEmpty() ? "" : v.get(0)));
            int s = r.statusCode();
            if (s == 301 || s == 302 || s == 303 || s == 307 || s == 308) {
                close(r);
                String loc = h.get("location");
                if (loc == null) {
                    throw new IllegalStateException("Redirect without Location");
                }
                current = current.resolve(loc);
                continue;
            }
            if ((s == 429 || s == 503) && h.containsKey("retry-after")) {
                close(r);
                throw new RateLimitedException(retryAfter(h.get("retry-after")));
            }
            if (s == 429) {
                close(r);
                throw new RateLimitedException(Duration.ofMinutes(1));
            }
            return new Response(s, h, read(r.body()));
        }
        throw new IllegalStateException("Too many redirects");
    }

    @Override
    public Response post(URI uri, Map<String, String> headers, byte[] body, Duration timeout) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new EgressDeniedException(String.valueOf(uri));
        }
        if (!allowed(uri.getHost(), allowedDomains)) {
            throw new EgressDeniedException(uri.getHost());
        }
        limiter.acquire();
        calls.incrementAndGet();
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(timeout == null ? requestTimeout : timeout)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).header("User-Agent", "basira-source/1.0");
        headers.forEach(b::header);
        HttpResponse<InputStream> r;
        try {
            r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
        lastStatus = r.statusCode();
        Map<String, String> h = new HashMap<>();
        r.headers().map().forEach((k, v) -> h.put(k.toLowerCase(Locale.ROOT), v.isEmpty() ? "" : v.get(0)));
        if (r.statusCode() == 429) {
            close(r);
            throw new RateLimitedException(h.containsKey("retry-after") ? retryAfter(h.get("retry-after")) : Duration.ofMinutes(1));
        }
        return new Response(r.statusCode(), h, read(r.body()));
    }

    @Override
    public WebSocketHandle openWebSocket(URI uri, Map<String, String> headers, java.util.function.Consumer<String> onText) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("ws") && !scheme.equals("wss")) {
            throw new EgressDeniedException(String.valueOf(uri));
        }
        if (!allowed(uri.getHost(), allowedDomains)) {
            throw new EgressDeniedException(uri.getHost());
        }
        limiter.acquire();
        calls.incrementAndGet();
        java.util.concurrent.CompletableFuture<Void> closed = new java.util.concurrent.CompletableFuture<>();
        java.net.http.WebSocket.Listener listener = new java.net.http.WebSocket.Listener() {
            private final StringBuilder partial = new StringBuilder();

            @Override
            public java.util.concurrent.CompletionStage<?> onText(java.net.http.WebSocket ws, CharSequence data, boolean last) {
                if (partial.length() + data.length() > maxBytes) {
                    partial.setLength(0);
                    closed.completeExceptionally(new IllegalStateException("Message larger than " + maxBytes + " bytes"));
                    ws.abort();
                    return null;
                }
                partial.append(data);
                if (last) {
                    String msg = partial.toString();
                    partial.setLength(0);
                    try {
                        onText.accept(msg);
                    } catch (RuntimeException e) {
                        // 单条消息处理失败不断开连接（由调用方计数）
                    }
                }
                ws.request(1);
                return null;
            }

            @Override
            public java.util.concurrent.CompletionStage<?> onBinary(java.net.http.WebSocket ws, java.nio.ByteBuffer data, boolean last) {
                ws.request(1); // 不使用二进制消息
                return null;
            }

            @Override
            public java.util.concurrent.CompletionStage<?> onClose(java.net.http.WebSocket ws, int status, String reason) {
                lastStatus = status;
                if (status == java.net.http.WebSocket.NORMAL_CLOSURE) {
                    closed.complete(null);
                } else {
                    closed.completeExceptionally(new IllegalStateException("Closed by remote: " + status + " " + reason));
                }
                return null;
            }

            @Override
            public void onError(java.net.http.WebSocket ws, Throwable error) {
                closed.completeExceptionally(error);
            }
        };
        java.net.http.WebSocket.Builder b = http.newWebSocketBuilder().connectTimeout(requestTimeout)
                .header("User-Agent", "basira-source/1.0");
        headers.forEach(b::header);
        java.net.http.WebSocket ws;
        try {
            ws = b.buildAsync(uri, listener).get(requestTimeout.toMillis() + 1000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            if (c instanceof java.net.http.WebSocketHandshakeException h) {
                lastStatus = h.getResponse().statusCode();
                if (lastStatus == 429) {
                    throw new RateLimitedException(Duration.ofMinutes(1));
                }
                throw new IllegalStateException("WebSocket handshake failed: HTTP " + lastStatus);
            }
            throw new IllegalStateException("WebSocket connect failed: " + c, c);
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("WebSocket connect timed out", e);
        }
        lastStatus = 101;
        return new WebSocketHandle() {
            @Override
            public void send(String text) {
                ws.sendText(text, true).join();
            }

            @Override
            public java.util.concurrent.CompletableFuture<Void> closed() {
                return closed;
            }

            @Override
            public void close() {
                if (!ws.isOutputClosed()) {
                    ws.sendClose(java.net.http.WebSocket.NORMAL_CLOSURE, "bye").orTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
                            .whenComplete((r, e) -> ws.abort());
                }
                closed.complete(null);
            }
        };
    }

    private Duration retryAfter(String v) {
        try {
            return Duration.ofSeconds(Math.max(1, Long.parseLong(v.trim())));
        } catch (NumberFormatException e) {
            try {
                Instant at = ZonedDateTime.parse(v.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration d = Duration.between(clock.instant(), at);
                return d.isNegative() ? Duration.ofSeconds(1) : d;
            } catch (RuntimeException e2) {
                return Duration.ofMinutes(1);
            }
        }
    }

    private byte[] read(InputStream in) {
        try (in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                if (out.size() + n > maxBytes) {
                    throw new IllegalStateException("Response larger than " + maxBytes + " bytes");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void close(HttpResponse<InputStream> r) {
        try {
            r.body().close();
        } catch (IOException ignored) {
            // 重定向、限流响应的响应体不需要
        }
    }
}
