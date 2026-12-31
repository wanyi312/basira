package com.basira.gateway.filter;

import com.basira.gateway.config.GatewayProperties;
import com.basira.gateway.security.Cidrs;
import java.net.InetSocketAddress;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/**
 * 最先执行：生成 trace_id、确定客户端真实 IP、删除客户端伪造的内部请求头、给所有响应加安全响应头。
 * 见《API网关详细设计》1.2、第 5 章。
 */
@Component
public class EdgeFilter implements WebFilter, Ordered {

    public static final int ORDER = Ordered.HIGHEST_PRECEDENCE;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final org.slf4j.Logger ACCESS = org.slf4j.LoggerFactory.getLogger("basira.gateway.access");
    private static final List<String> SPOOFABLE_EXACT = List.of("x-org-id", "x-account-id", "x-real-ip",
            "x-forwarded-for", "x-forwarded-host", "x-forwarded-proto", "x-forwarded-port", "forwarded",
            "x-trace-id", "traceparent", "tracestate");

    private final Cidrs trustedProxies;

    public EdgeFilter(GatewayProperties props) {
        this.trustedProxies = new Cidrs(props.getTrustedProxies());
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        ServerHttpRequest req = exchange.getRequest();
        String traceId = HexFormat.of().formatHex(bytes(16));
        String clientIp = clientIp(req);
        exchange.getAttributes().put(Exchanges.TRACE_ID, traceId);
        exchange.getAttributes().put(Exchanges.CLIENT_IP, clientIp);

        ServerHttpRequest mutated = req.mutate().headers(h -> {
            for (String name : List.copyOf(h.keySet())) {
                String n = name.toLowerCase(Locale.ROOT);
                if (n.startsWith("x-basira-") || n.startsWith("x-user-") || SPOOFABLE_EXACT.contains(n)) {
                    h.remove(name);
                }
            }
            h.set("X-Trace-Id", traceId);
            h.set("traceparent", "00-" + traceId + "-" + HexFormat.of().formatHex(bytes(8)) + "-01");
            h.set("X-Forwarded-For", clientIp);
            h.set("X-Real-IP", clientIp);
        }).build();
        // 客户端（浏览器）标识头只在刷新令牌接口的 CSRF 检查中使用，检查前保留在属性中
        String client = req.getHeaders().getFirst("X-Basira-Client");
        if (client != null) {
            exchange.getAttributes().put("basira.clientHeader", client);
        }

        exchange.getResponse().beforeCommit(() -> {
            HttpHeaders h = exchange.getResponse().getHeaders();
            h.remove("Server");
            h.remove("X-Powered-By");
            h.set("X-Trace-Id", traceId);
            h.set("X-Content-Type-Options", "nosniff");
            h.set("X-Frame-Options", "DENY");
            h.set("Referrer-Policy", "no-referrer");
            h.set("Cache-Control", "no-store");
            h.set("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'");
            // HSTS 由入口 Nginx 统一设置：使用自签证书期间不发送（《API网关详细设计》5.1）
            return Mono.empty();
        });
        long start = System.nanoTime();
        return chain.filter(exchange.mutate().request(mutated).build())
                .doFinally(signal -> accessLog(exchange, req, clientIp, traceId, start));
    }

    /** 访问日志：不记录查询参数、Authorization、Cookie 和请求体（《API网关详细设计》第 7 章）。 */
    private static void accessLog(ServerWebExchange exchange, ServerHttpRequest req, String ip, String traceId,
                                  long start) {
        var claims = Exchanges.claims(exchange);
        var status = exchange.getResponse().getStatusCode();
        ACCESS.info("method={} path={} status={} ms={} ip={} account={} org={} trace_id={}", req.getMethod(),
                req.getPath().value(), status == null ? 0 : status.value(), (System.nanoTime() - start) / 1_000_000,
                ip, claims == null ? "-" : claims.subject(), claims == null ? "-" : claims.orgId(), traceId);
    }

    /**
     * 只有直接对端是可信代理（入口 Nginx）时才读取 X-Forwarded-For，并从右往左取第一个不可信的地址：
     * 客户端可以在最左边伪造任意地址，但无法伪造可信代理追加在右边的值。
     */
    public String clientIp(ServerHttpRequest req) {
        InetSocketAddress remote = req.getRemoteAddress();
        String peer = remote == null || remote.getAddress() == null ? "unknown" : remote.getAddress().getHostAddress();
        String xff = req.getHeaders().getFirst("X-Forwarded-For");
        if (xff == null || !trustedProxies.contains(peer)) {
            return peer;
        }
        String[] hops = xff.split(",");
        for (int i = hops.length - 1; i >= 0; i--) {
            String hop = hops[i].trim();
            if (!hop.isEmpty() && !trustedProxies.contains(hop)) {
                return hop;
            }
        }
        return peer;
    }

    private static byte[] bytes(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }
}
