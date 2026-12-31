package com.basira.gateway.filter;

import com.basira.gateway.error.ErrorWriter;
import com.basira.gateway.error.GatewayErrors;
import com.basira.gateway.route.RouteCatalog;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** 白名单路由：不在路由表中的路径返回 404，不透露服务或接口是否存在。健康检查等管理端点不在 /api 下，不受影响。 */
@Component
public class WhitelistFilter implements WebFilter, Ordered {

    public static final int ORDER = EdgeFilter.ORDER + 10;

    private final RouteCatalog catalog;

    public WhitelistFilter(RouteCatalog catalog) {
        this.catalog = catalog;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String rawPath = exchange.getRequest().getPath().value();
        if (!rawPath.startsWith(RouteCatalog.PREFIX)) {
            return rawPath.startsWith("/actuator/") ? chain.filter(exchange)
                    : ErrorWriter.write(exchange, GatewayErrors.NOT_FOUND);
        }
        return catalog.match(rawPath)
                .map(m -> {
                    exchange.getAttributes().put(Exchanges.MATCH, m);
                    return chain.filter(exchange);
                })
                .orElseGet(() -> ErrorWriter.write(exchange, GatewayErrors.NOT_FOUND));
    }
}
