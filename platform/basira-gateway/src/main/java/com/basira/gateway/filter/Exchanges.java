package com.basira.gateway.filter;

import com.basira.gateway.route.RouteCatalog;
import com.basira.sdk.security.TokenClaims;
import org.springframework.web.server.ServerWebExchange;

/** 过滤器之间通过请求属性传递的数据。 */
public final class Exchanges {

    public static final String TRACE_ID = "basira.traceId";
    public static final String CLIENT_IP = "basira.clientIp";
    public static final String MATCH = "basira.match";
    public static final String CLAIMS = "basira.claims";

    private Exchanges() {
    }

    public static String traceId(ServerWebExchange e) {
        return e.getAttribute(TRACE_ID);
    }

    public static String clientIp(ServerWebExchange e) {
        String ip = e.getAttribute(CLIENT_IP);
        return ip != null ? ip : "unknown";
    }

    public static RouteCatalog.Match match(ServerWebExchange e) {
        return e.getAttribute(MATCH);
    }

    public static TokenClaims claims(ServerWebExchange e) {
        return e.getAttribute(CLAIMS);
    }
}
