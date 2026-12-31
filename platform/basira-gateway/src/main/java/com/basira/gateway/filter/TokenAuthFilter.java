package com.basira.gateway.filter;

import com.basira.gateway.audit.GatewayAudit;
import com.basira.gateway.audit.ProbeCounter;
import com.basira.gateway.error.ErrorWriter;
import com.basira.gateway.error.GatewayErrors;
import com.basira.gateway.ratelimit.GatewayStore;
import com.basira.gateway.route.RouteCatalog;
import com.basira.gateway.route.RouteGroup;
import com.basira.sdk.core.crypto.TokenVerifier;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.security.TokenClaims;
import java.util.Arrays;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/**
 * 令牌校验（《API网关详细设计》1.1）。复用 SDK 的 {@link TokenVerifier}，规则与下游一致；
 * 另外拒绝服务令牌、检查会话吊销名单。不检查授权版本，那由下游 SDK 完成。
 */
@Component
public class TokenAuthFilter implements WebFilter, Ordered {

    public static final int ORDER = WhitelistFilter.ORDER + 10;
    public static final String WS_PROTOCOL = "basira.v1";

    private static final Logger log = LoggerFactory.getLogger(TokenAuthFilter.class);

    private final TokenVerifier verifier;
    private final GatewayStore store;
    private final GatewayAudit audit;
    private final ProbeCounter probes;

    public TokenAuthFilter(TokenVerifier verifier, GatewayStore store, GatewayAudit audit, ProbeCounter probes) {
        this.verifier = verifier;
        this.store = store;
        this.audit = audit;
        this.probes = probes;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        RouteCatalog.Match match = Exchanges.match(exchange);
        if (match == null || match.group() == RouteGroup.PUBLIC) {
            return chain.filter(exchange);
        }
        HttpHeaders headers = exchange.getRequest().getHeaders();
        boolean websocket = "websocket".equalsIgnoreCase(headers.getUpgrade());
        String token = websocket ? webSocketToken(headers) : bearer(headers);
        if (token == null) {
            return reject(exchange, GatewayErrors.TOKEN_INVALID);
        }
        // 校验签名是 CPU 计算；遇到新的 kid 时可能要拉取公钥（阻塞的 HTTP 调用），因此放到弹性线程池执行
        return Mono.fromCallable(() -> TokenClaims.from(verifier.verify(token)))
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(claims -> authenticated(exchange, chain, claims, token, websocket))
                .onErrorResume(BasiraException.class, e -> reject(exchange,
                        SdkErrors.TOKEN_EXPIRED.equals(e.errorCode()) ? GatewayErrors.TOKEN_EXPIRED : GatewayErrors.TOKEN_INVALID))
                .onErrorResume(IllegalStateException.class, e -> {
                    log.error("Cannot verify tokens: {}", e.getMessage());
                    return ErrorWriter.write(exchange, GatewayErrors.UPSTREAM_UNAVAILABLE);
                });
    }

    private Mono<Void> authenticated(ServerWebExchange exchange, WebFilterChain chain, TokenClaims claims,
                                     String token, boolean websocket) {
        exchange.getAttributes().put(Exchanges.CLAIMS, claims);
        if (claims.isService()) {
            audit.serviceTokenRejected(exchange);
            return ErrorWriter.write(exchange, GatewayErrors.SERVICE_TOKEN);
        }
        if (claims.sessionId() == null) {
            return reject(exchange, GatewayErrors.TOKEN_INVALID);
        }
        return store.isRevoked(claims.sessionId())
                .onErrorMap(e -> new StoreDown(e))
                .flatMap(revoked -> {
                    if (revoked) {
                        return ErrorWriter.write(exchange, GatewayErrors.SESSION_REVOKED);
                    }
                    if (!websocket) {
                        return chain.filter(exchange);
                    }
                    // 浏览器无法给 WebSocket 握手设置请求头：令牌放在子协议中，这里改写成 Authorization，子协议只保留 basira.v1
                    var req = exchange.getRequest().mutate().headers(h -> {
                        h.setBearerAuth(token);
                        h.set("Sec-WebSocket-Protocol", WS_PROTOCOL);
                    }).build();
                    return chain.filter(exchange.mutate().request(req).build());
                })
                .onErrorResume(StoreDown.class, e -> {
                    // 宁可暂时不可用，也不放行可能已吊销的会话
                    log.error("Revocation store unavailable", e.getCause());
                    return ErrorWriter.write(exchange, GatewayErrors.STORE_UNAVAILABLE);
                });
    }

    private Mono<Void> reject(ServerWebExchange exchange, com.basira.sdk.core.error.ErrorCode code) {
        int failures = probes.fail(Exchanges.clientIp(exchange));
        if (failures > 0) {
            audit.tokenProbing(exchange, failures);
        }
        return ErrorWriter.write(exchange, code);
    }

    static String bearer(HttpHeaders h) {
        String v = h.getFirst(HttpHeaders.AUTHORIZATION);
        if (v == null || v.length() < 8 || !v.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String t = v.substring(7).trim();
        return t.isEmpty() ? null : t;
    }

    /** {@code Sec-WebSocket-Protocol: basira.v1, <token>}。 */
    public static String webSocketToken(HttpHeaders h) {
        List<String> values = h.getOrEmpty("Sec-WebSocket-Protocol").stream()
                .flatMap(v -> Arrays.stream(v.split(",")))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        if (values.size() != 2 || !WS_PROTOCOL.equals(values.get(0))) {
            return null;
        }
        return values.get(1);
    }

    private static final class StoreDown extends RuntimeException {
        StoreDown(Throwable cause) {
            super(cause);
        }
    }
}
