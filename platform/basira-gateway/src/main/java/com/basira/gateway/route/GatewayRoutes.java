package com.basira.gateway.route;

import com.basira.gateway.config.GatewayProperties;
import java.net.ConnectException;
import java.time.Duration;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.cloud.gateway.support.RouteMetadataUtils;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;

/**
 * 每个服务三类路由：WebSocket 握手（不超时、不熔断）、配置了单独超时的路径、其余路径。
 * 路由只负责转发；放行哪些路径由 {@link RouteCatalog} 在此之前决定。外部路径去掉 /api/&lt;服务&gt; 两段后转发。
 */
@Configuration(proxyBeanMethods = false)
public class GatewayRoutes {

    /** 每次刷新（启动、配置热更新后的 RefreshRoutesEvent）都按当前配置重新生成路由。 */
    @Bean
    RouteLocator basiraRoutes(RouteLocatorBuilder builder, GatewayProperties props) {
        return () -> build(builder, props).getRoutes();
    }

    static RouteLocator build(RouteLocatorBuilder builder, GatewayProperties props) {
        RouteLocatorBuilder.Builder routes = builder.routes();
        int order = 0;
        for (var entry : props.getServices().entrySet()) {
            String name = entry.getKey();
            GatewayProperties.Service svc = entry.getValue();
            String all = RouteCatalog.PREFIX + name + "/**";
            String uri = svc.getUri();

            routes.route(name + "-ws", r -> r.order(-1000)
                    .header("Upgrade", "(?i)websocket").and().path(all)
                    .filters(f -> f.stripPrefix(2))
                    .metadata(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, -1)
                    .uri(uri));

            for (GatewayProperties.Timeout t : svc.getTimeouts()) {
                Duration timeout = t.getTimeout();
                boolean longRunning = timeout.compareTo(props.getDefaultTimeout()) > 0;
                String[] paths = t.getPaths().stream().map(p -> RouteCatalog.PREFIX + name + p).toArray(String[]::new);
                routes.route(name + "-t" + (++order), r -> r.order(-500).path(paths)
                        .filters(f -> {
                            f.stripPrefix(2).circuitBreaker(c -> c.setName(name));
                            // SSE 等长请求不重试：重试会让用户看到重复的输出
                            return longRunning ? f : f.retry(c -> retryConnectFailures(c));
                        })
                        .metadata(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, timeout.toMillis())
                        .uri(uri));
            }

            routes.route(name, r -> r.order(0).path(all)
                    .filters(f -> f.stripPrefix(2)
                            .circuitBreaker(c -> c.setName(name))
                            .retry(c -> retryConnectFailures(c)))
                    .metadata(RouteMetadataUtils.RESPONSE_TIMEOUT_ATTR, props.getDefaultTimeout().toMillis())
                    .uri(uri));
        }
        return routes.build();
    }

    /** 只对 GET 在连接失败时重试一次：请求还没有到达下游，重试是安全的。写请求不在网关重试。 */
    private static void retryConnectFailures(
            org.springframework.cloud.gateway.filter.factory.RetryGatewayFilterFactory.RetryConfig c) {
        c.setRetries(1);
        c.setMethods(HttpMethod.GET);
        c.setSeries();
        c.setStatuses();
        c.setExceptions(ConnectException.class);
        c.setBackoff(null);
    }

}
