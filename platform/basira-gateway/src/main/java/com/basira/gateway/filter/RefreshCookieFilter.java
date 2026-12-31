package com.basira.gateway.filter;

import com.basira.gateway.config.GatewayProperties;
import com.basira.gateway.error.ErrorWriter;
import com.basira.gateway.error.GatewayErrors;
import com.basira.gateway.ratelimit.RateLimitFilter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.reactivestreams.Publisher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpCookie;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * refresh_token 只放在 HttpOnly Cookie 中（《API网关详细设计》第 4 章）：
 * 登录类接口的响应中有 refresh_token 时移入 Cookie 并从响应体删除；刷新时从 Cookie 取出放进请求体；退出时清除 Cookie。
 * 这几个接口都要求 Origin 是已配置的前端来源，并带 {@code X-Basira-Client: web}（跨站表单无法设置自定义请求头）。
 */
@Component
public class RefreshCookieFilter implements WebFilter, Ordered {

    public static final int ORDER = RateLimitFilter.ORDER + 10;
    public static final String AUTH_PREFIX = "/api/iam/auth/";
    /** 响应可能带 refresh_token 的接口。 */
    static final Set<String> ISSUING = Set.of("login", "mfa/verify", "mfa/enroll/confirm",
            "password/change-by-ticket", "refresh");

    /** 代管令牌：账号权限服务不再返回 refresh_token；网关再兜底删除，且不写 Cookie（不能覆盖本人会话的 Cookie）。 */
    static final java.util.regex.Pattern DELEGATION_TOKEN = java.util.regex.Pattern.compile("^/api/iam/delegations/[^/]+/token$");

    private static final Logger log = LoggerFactory.getLogger(RefreshCookieFilter.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final GatewayProperties.Cookie cookie;
    private final Set<String> origins;
    private final Clock clock;

    public RefreshCookieFilter(GatewayProperties props, Clock clock) {
        this.cookie = props.getRefreshCookie();
        this.origins = Set.copyOf(props.getFrontendOrigins());
        this.clock = clock;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String path = exchange.getRequest().getPath().value();
        if (Exchanges.match(exchange) != null && exchange.getRequest().getMethod() == HttpMethod.POST
                && DELEGATION_TOKEN.matcher(path).matches()) {
            return chain.filter(exchange.mutate().response(new TokenMovingResponse(exchange.getResponse(), false, true)).build());
        }
        if (Exchanges.match(exchange) == null || !path.startsWith(AUTH_PREFIX)
                || exchange.getRequest().getMethod() != HttpMethod.POST) {
            return chain.filter(exchange);
        }
        String op = path.substring(AUTH_PREFIX.length());
        boolean logout = op.equals("logout");
        boolean refresh = op.equals("refresh");
        if (!ISSUING.contains(op) && !logout) {
            return chain.filter(exchange);
        }
        if (!trustedOrigin(exchange)) {
            return ErrorWriter.write(exchange, GatewayErrors.CSRF);
        }
        ServerWebExchange ex = exchange;
        if (refresh) {
            HttpCookie c = exchange.getRequest().getCookies().getFirst(cookie.getName());
            if (c == null || c.getValue().isBlank()) {
                return ErrorWriter.write(exchange, GatewayErrors.TOKEN_INVALID);
            }
            ex = withBody(ex, Map.of("refresh_token", c.getValue()));
        }
        if (logout) {
            // 无论下游结果如何都清除 Cookie
            ServerHttpResponse resp = ex.getResponse();
            resp.beforeCommit(() -> {
                resp.addCookie(clear());
                return Mono.empty();
            });
            return chain.filter(ex);
        }
        return chain.filter(ex.mutate().response(new TokenMovingResponse(ex.getResponse(), refresh, false)).build());
    }

    private boolean trustedOrigin(ServerWebExchange exchange) {
        String origin = exchange.getRequest().getHeaders().getOrigin();
        Object client = exchange.getAttribute("basira.clientHeader");
        return origin != null && origins.contains(origin) && "web".equals(client);
    }

    private static ServerWebExchange withBody(ServerWebExchange ex, Map<String, Object> body) {
        byte[] bytes;
        try {
            bytes = JSON.writeValueAsBytes(body);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.putAll(ex.getRequest().getHeaders());
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setContentLength(bytes.length);
        headers.remove(HttpHeaders.TRANSFER_ENCODING);
        var req = new ServerHttpRequestDecorator(ex.getRequest()) {
            @Override
            public HttpHeaders getHeaders() {
                return headers;
            }

            @Override
            public Flux<DataBuffer> getBody() {
                return Flux.defer(() -> Flux.just(ex.getResponse().bufferFactory().wrap(bytes)));
            }
        };
        return ex.mutate().request(req).build();
    }

    ResponseCookie issue(String value, Duration maxAge) {
        return ResponseCookie.from(cookie.getName(), value).httpOnly(true).secure(cookie.isSecure())
                .sameSite("Strict").path("/api/iam/auth").maxAge(maxAge).build();
    }

    ResponseCookie clear() {
        return issue("", Duration.ZERO);
    }

    /** 缓冲登录类接口的 JSON 响应（很小），把 refresh_token 移到 Cookie。 */
    private final class TokenMovingResponse extends ServerHttpResponseDecorator {

        private final boolean refresh;
        /** 只删除 refresh_token，不写 Cookie。 */
        private final boolean stripOnly;

        TokenMovingResponse(ServerHttpResponse delegate, boolean refresh, boolean stripOnly) {
            super(delegate);
            this.refresh = refresh;
            this.stripOnly = stripOnly;
        }

        @Override
        public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
            MediaType type = getHeaders().getContentType();
            if (type == null || !MediaType.APPLICATION_JSON.isCompatibleWith(type)) {
                return super.writeWith(body);
            }
            return DataBufferUtils.join(Flux.from(body)).flatMap(buf -> {
                byte[] bytes = new byte[buf.readableByteCount()];
                buf.read(bytes);
                DataBufferUtils.release(buf);
                byte[] out = rewrite(bytes);
                getHeaders().setContentLength(out.length);
                getHeaders().remove(HttpHeaders.TRANSFER_ENCODING);
                return super.writeWith(Mono.just(bufferFactory().wrap(out)));
            });
        }

        private byte[] rewrite(byte[] bytes) {
            JsonNode root;
            try {
                root = JSON.readTree(bytes);
            } catch (Exception e) {
                return bytes;
            }
            JsonNode data = root.path("data");
            // 登录类接口返回 {tokens: {...}}，刷新接口直接返回令牌
            JsonNode tokens = data.has("tokens") ? data.get("tokens") : data;
            if (tokens instanceof ObjectNode t && t.hasNonNull("refresh_token")) {
                String rt = t.get("refresh_token").asText();
                t.remove("refresh_token");
                if (stripOnly) {
                    log.warn("Removed refresh_token from a delegation token response");
                } else {
                    addCookie(issue(rt, maxAge(t.path("session_expires_at"))));
                }
            } else if (refresh && getStatusCode() != null && getStatusCode().value() == 401) {
                addCookie(clear()); // 会话已失效，Cookie 也没有用了
            }
            try {
                return JSON.writeValueAsBytes(root);
            } catch (Exception e) {
                log.error("Cannot rewrite auth response", e);
                return "{}".getBytes(StandardCharsets.UTF_8);
            }
        }

        private Duration maxAge(JsonNode expiresAt) {
            try {
                Instant exp = expiresAt.isNumber()
                        ? Instant.ofEpochMilli((long) (expiresAt.asDouble() * 1000))
                        : Instant.parse(expiresAt.asText());
                Duration d = Duration.between(clock.instant(), exp);
                return d.isNegative() ? Duration.ZERO : d;
            } catch (Exception e) {
                return Duration.ofHours(8); // 缺少会话到期时间时用会话的默认上限，账号权限服务仍会按实际有效期校验
            }
        }
    }
}
