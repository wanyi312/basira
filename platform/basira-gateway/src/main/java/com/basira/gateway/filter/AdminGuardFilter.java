package com.basira.gateway.filter;

import com.basira.gateway.audit.GatewayAudit;
import com.basira.gateway.config.GatewayProperties;
import com.basira.gateway.error.ErrorWriter;
import com.basira.gateway.error.GatewayErrors;
import com.basira.gateway.route.RouteCatalog;
import com.basira.gateway.route.RouteGroup;
import com.basira.gateway.security.Cidrs;
import com.basira.sdk.security.TokenClaims;
import java.util.Set;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

/** 管理类接口：来源 IP 白名单（为空时不限制）和粗粒度角色检查（《API网关详细设计》1.3）。 */
@Component
public class AdminGuardFilter implements WebFilter, Ordered {

    public static final int ORDER = TokenAuthFilter.ORDER + 10;

    private volatile Cidrs allowed;
    private volatile Set<String> roles;
    private final GatewayAudit audit;

    public AdminGuardFilter(GatewayProperties props, GatewayAudit audit) {
        reload(props.getAdmin());
        this.audit = audit;
    }

    /** 替换管理接口的来源网段和角色（配置热更新）。 */
    public void reload(GatewayProperties.Admin admin) {
        Cidrs c = new Cidrs(admin.getAllowedCidrs());
        Set<String> r = Set.copyOf(admin.getRoles());
        this.allowed = c;
        this.roles = r;
    }

    @Override
    public int getOrder() {
        return ORDER;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        RouteCatalog.Match match = Exchanges.match(exchange);
        if (match == null || match.group() != RouteGroup.ADMIN) {
            return chain.filter(exchange);
        }
        if (!allowed.isEmpty() && !allowed.contains(Exchanges.clientIp(exchange))) {
            audit.adminIpDenied(exchange);
            return ErrorWriter.write(exchange, GatewayErrors.ADMIN_IP_DENIED);
        }
        TokenClaims claims = Exchanges.claims(exchange);
        if (claims == null || claims.roles().stream().noneMatch(this::isAdminRole)) {
            return ErrorWriter.write(exchange, GatewayErrors.ADMIN_ROLE_REQUIRED);
        }
        return chain.filter(exchange);
    }

    /** 平台角色 ID 为 {@code ROLE-<编码>}，组织角色为 {@code <组织ID>:<编码>}；这里只看编码。 */
    public boolean isAdminRole(String roleId) {
        int sep = Math.max(roleId.lastIndexOf(':'), roleId.startsWith("ROLE-") ? 4 : -1);
        return roles.contains(sep >= 0 ? roleId.substring(sep + 1) : roleId);
    }
}
