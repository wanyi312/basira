package com.basira.gateway.error;

import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.net.ConnectException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.web.reactive.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

/**
 * 把路由过程中的异常（下游不可达、超时、熔断打开）转换为统一的错误响应，不暴露内部细节。
 * 下游正常返回的 4xx、5xx 响应不经过这里，原样转发。
 */
@Component
@Order(-2)
public class GatewayErrorHandler implements ErrorWebExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GatewayErrorHandler.class);

    @Override
    public Mono<Void> handle(ServerWebExchange exchange, Throwable ex) {
        if (hasCause(ex, TimeoutException.class) || status(ex) == 504) {
            log.warn("Upstream timeout {} {}", exchange.getRequest().getMethod(), exchange.getRequest().getPath());
            return ErrorWriter.write(exchange, GatewayErrors.UPSTREAM_TIMEOUT);
        }
        if (hasCause(ex, CallNotPermittedException.class) || hasCause(ex, ConnectException.class)
                || hasCause(ex, java.net.UnknownHostException.class) || status(ex) == 503) {
            log.warn("Upstream unavailable {} {}: {}", exchange.getRequest().getMethod(),
                    exchange.getRequest().getPath(), ex.toString());
            return ErrorWriter.write(exchange, GatewayErrors.UPSTREAM_UNAVAILABLE);
        }
        int status = status(ex);
        if (status == 404) {
            return ErrorWriter.write(exchange, GatewayErrors.NOT_FOUND);
        }
        log.error("Gateway error {} {}", exchange.getRequest().getMethod(), exchange.getRequest().getPath(), ex);
        return ErrorWriter.write(exchange, GatewayErrors.BAD_UPSTREAM);
    }

    private static int status(Throwable ex) {
        if (ex instanceof ResponseStatusException rse) {
            HttpStatusCode s = rse.getStatusCode();
            return s.value();
        }
        return 0;
    }

    private static boolean hasCause(Throwable ex, Class<? extends Throwable> type) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }
}
