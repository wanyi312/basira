package com.basira.gateway.ratelimit;

import com.basira.gateway.config.GatewayProperties;
import com.basira.gateway.error.ErrorWriter;
import com.basira.gateway.error.GatewayErrors;
import com.basira.gateway.filter.AdminGuardFilter;
import com.basira.gateway.filter.Exchanges;
import com.basira.sdk.core.error.ErrorCode;
import com.basira.sdk.security.TokenClaims;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.http.server.PathContainer;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * 限流（《API网关详细设计》3.1）。所有匹配的规则依次检查，任何一条超出即返回 429 和 Retry-After。
 * 按账号、组织计数的规则只对带令牌的请求生效。存储不可用时放行：限流失效只影响可用性，不影响安全。
 */
@Component
public class RateLimitFilter implements WebFilter, Ordered {

    public static final int ORDER = AdminGuardFilter.ORDER + 10;
    private static final Logger log = LoggerFactory.getLogger(RateLimitFilter.class);

    record Rule(String name, GatewayProperties.RateLimit.Key key, List<PathPattern> paths, List<PathPattern> excludes,
                Set<String> methods, int capacity, Duration refill, ErrorCode error) {

        boolean applies(String method, PathContainer path) {
            return (methods.isEmpty() || methods.contains(method)) && paths.stream().anyMatch(p -> p.matches(path))
                    && excludes.stream().noneMatch(p -> p.matches(path));
        }
    }

    private volatile List<Rule> rules;
    private final GatewayStore store;
    private final com.basira.gateway.audit.GatewayMetrics metrics;

    public RateLimitFilter(GatewayProperties props, GatewayStore store, com.basira.gateway.audit.GatewayMetrics metrics) {
        this.store = store;
        this.metrics = metrics;
        this.rules = props.getRateLimits().stream().map(RateLimitFilter::compile).toList();
    }

    /** 替换限流规则（配置热更新）。规则不合法时抛异常，原规则不变。计数按规则名保存，同名规则沿用已有计数。 */
    public void reload(List<GatewayProperties.RateLimit> limits) {
        this.rules = limits.stream().map(RateLimitFilter::compile).toList();
    }

    /** 校验限流规则能否生效（热更新前调用）。 */
    public static void validate(List<GatewayProperties.RateLimit> limits) {
        limits.forEach(RateLimitFilter::compile);
    }

    static Rule compile(GatewayProperties.RateLimit r) {
        if (r.getRate() <= 0) {
            throw new IllegalArgumentException("Rate limit " + r.getName() + " needs a positive rate");
        }
        int capacity = r.getBurst() > 0 ? r.getBurst() : r.getRate();
        ErrorCode error = switch (r.getCode()) {
            case 2 -> GatewayErrors.ORG_RATE_LIMITED;
            case 3 -> GatewayErrors.COSTLY_RATE_LIMITED;
            default -> GatewayErrors.RATE_LIMITED;
        };
        return new Rule(r.getName(), r.getKey(),
                r.getPaths().stream().map(PathPatternParser.defaultInstance::parse).toList(),
                r.getExcludePaths().stream().map(PathPatternParser.defaultInstance::parse).toList(),
                r.getMethods().stream().map(m -> m.toUpperCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet()),
                capacity, r.getPeriod().dividedBy(r.getRate()), error);
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (Exchanges.match(exchange) == null) {
            return chain.filter(exchange);
        }
        String method = exchange.getRequest().getMethod().name();
        PathContainer path = PathContainer.parsePath(exchange.getRequest().getPath().value());
        TokenClaims claims = Exchanges.claims(exchange);
        List<Rule> matched = rules.stream().filter(r -> r.applies(method, path)).toList();
        return Flux.fromIterable(matched)
                .concatMap(rule -> {
                    String subject = subject(rule, exchange, claims);
                    if (subject == null) {
                        return Mono.<Denied>empty();
                    }
                    return store.acquire(rule.name() + ":" + subject, rule.capacity(), rule.refill())
                            .filter(a -> !a.allowed())
                            .map(a -> new Denied(rule, a.waitMillis()))
                            .onErrorResume(e -> {
                                log.warn("Rate limit store unavailable, allowing request: {}", e.toString());
                                return Mono.empty();
                            });
                })
                .next()
                .map(d -> {
                    metrics.rateLimited(d.rule().name());
                    return ErrorWriter.tooMany(exchange, d.rule().error(), (d.waitMillis() + 999) / 1000);
                })
                .switchIfEmpty(Mono.fromSupplier(() -> chain.filter(exchange)))
                .flatMap(m -> m);
    }

    private static String subject(Rule rule, ServerWebExchange exchange, TokenClaims claims) {
        return switch (rule.key()) {
            case IP -> Exchanges.clientIp(exchange);
            case ACCOUNT -> claims == null ? null : claims.subject();
            case ORG -> claims == null ? null : claims.orgId();
        };
    }

    private record Denied(Rule rule, long waitMillis) {
    }
}
