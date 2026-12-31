package com.basira.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.gateway.audit.GatewayAudit;
import com.basira.gateway.config.GatewayProperties;
import com.basira.gateway.config.RecordingAuditSender;
import com.basira.gateway.error.GatewayErrors;
import com.basira.gateway.filter.AdminGuardFilter;
import com.basira.gateway.filter.EdgeFilter;
import com.basira.gateway.filter.Exchanges;
import com.basira.gateway.ratelimit.GatewayStore;
import com.basira.gateway.ratelimit.MemoryGatewayStore;
import com.basira.gateway.route.RouteCatalog;
import com.basira.gateway.route.RouteGroup;
import com.basira.gateway.security.Cidrs;
import com.basira.sdk.core.error.ErrorMessages;
import com.basira.sdk.security.TokenClaims;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.WebFilterChain;
import reactor.core.publisher.Mono;

class GatewayUnitTest {

    @Test
    void cidrMatching() {
        Cidrs c = new Cidrs(List.of("10.0.0.0/8", "192.168.1.7", "fd00::/8"));
        assertThat(c.contains("10.200.3.4")).isTrue();
        assertThat(c.contains("11.0.0.1")).isFalse();
        assertThat(c.contains("192.168.1.7")).isTrue();
        assertThat(c.contains("192.168.1.8")).isFalse();
        assertThat(c.contains("fd12::1")).isTrue();
        assertThat(c.contains("fe80::1")).isFalse();
        assertThat(c.contains("example.com")).isFalse();
        assertThat(c.contains(null)).isFalse();
    }

    @Test
    void clientIpTrustsOnlyConfiguredProxies() {
        GatewayProperties p = new GatewayProperties();
        p.setTrustedProxies(List.of("10.0.0.0/24"));
        EdgeFilter edge = new EdgeFilter(p);
        // 来自入口 Nginx：从右往左取第一个不可信地址，客户端在最左边伪造的值被忽略
        var viaProxy = MockServerHttpRequest.get("/api/x").remoteAddress(new InetSocketAddress("10.0.0.5", 1))
                .header("X-Forwarded-For", "6.6.6.6, 203.0.113.9, 10.0.0.4").build();
        assertThat(edge.clientIp(viaProxy)).isEqualTo("203.0.113.9");
        // 直接访问网关：不信任 X-Forwarded-For
        var direct = MockServerHttpRequest.get("/api/x").remoteAddress(new InetSocketAddress("198.51.100.2", 1))
                .header("X-Forwarded-For", "6.6.6.6").build();
        assertThat(edge.clientIp(direct)).isEqualTo("198.51.100.2");
    }

    @Test
    void routeCatalogGroupsAndInternalPaths() {
        GatewayProperties.Service iam = new GatewayProperties.Service();
        iam.setPublicPaths(List.of("/auth/login"));
        iam.setWorkbenchPaths(List.of("/me", "/me/**", "/**"));
        iam.setAdminPaths(List.of("/orgs/**"));
        RouteCatalog c = new RouteCatalog(Map.of("iam", iam));
        assertThat(c.match("/api/iam/auth/login")).get().extracting(RouteCatalog.Match::group).isEqualTo(RouteGroup.PUBLIC);
        assertThat(c.match("/api/iam/orgs/ORG-1")).get().extracting(RouteCatalog.Match::group).isEqualTo(RouteGroup.ADMIN);
        assertThat(c.match("/api/iam/me")).get().extracting(RouteCatalog.Match::innerPath).isEqualTo("/me");
        // 即使配置了 /** 也不放行 /internal
        assertThat(c.match("/api/iam/internal/x")).isEmpty();
        assertThat(c.match("/api/iam//internal/x")).isEmpty();
        assertThat(c.match("/api/iam/INTERNAL/x")).isEmpty();
        assertThat(c.match("/api/iam/a/%2E%2E/internal")).isEmpty();
        assertThat(c.match("/api/iam/a/..")).isEmpty();
        assertThat(c.match("/api/iam")).isEmpty();
        assertThat(c.match("/api//iam/me")).isEmpty();
    }

    @Test
    void adminIpAllowlistDeniesAndAudits() {
        GatewayProperties p = new GatewayProperties();
        p.getAdmin().setAllowedCidrs(List.of("10.8.0.0/16"));
        RecordingAuditSender sender = new RecordingAuditSender();
        AdminGuardFilter f = new AdminGuardFilter(p, new GatewayAudit(Clock.systemUTC(), "t", sender));
        TokenClaims admin = new TokenClaims("ACC-1", "SES-1", "PLATFORM", "PLATFORM", "PLATFORM",
                Set.of("ROLE-SYS_ADMIN"), 1, Set.of(), null);
        WebFilterChain pass = ex -> Mono.empty();

        var outside = exchange("192.0.2.1", admin);
        f.filter(outside, pass).block();
        assertThat(outside.getResponse().getStatusCode().value()).isEqualTo(403);
        assertThat(sender.events()).singleElement().asString().contains("gateway.admin.ip-denied");

        var inside = exchange("10.8.3.3", admin);
        f.filter(inside, pass).block();
        assertThat(inside.getResponse().getStatusCode()).isNull();

        assertThat(f.isAdminRole("ROLE-SEC_AUDITOR")).isTrue();
        assertThat(f.isAdminRole("ORG-A:ORG_ADMIN")).isTrue();
        assertThat(f.isAdminRole("PUBLIC:PUBLIC_CURATOR")).isTrue();
        assertThat(f.isAdminRole("ORG-A:ANALYST")).isFalse();
        assertThat(f.isAdminRole("ORG-A:ROLE-SYS_ADMIN")).isFalse();
    }

    private static MockServerWebExchange exchange(String ip, TokenClaims claims) {
        var ex = MockServerWebExchange.from(MockServerHttpRequest.get("/api/iam/orgs").build());
        ex.getAttributes().put(Exchanges.CLIENT_IP, ip);
        ex.getAttributes().put(Exchanges.MATCH, new RouteCatalog.Match("iam", "/orgs", RouteGroup.ADMIN));
        ex.getAttributes().put(Exchanges.CLAIMS, claims);
        return ex;
    }

    @Test
    void webSocketTokenComesFromSubprotocol() {
        var h = new org.springframework.http.HttpHeaders();
        h.add("Sec-WebSocket-Protocol", "basira.v1, eyJ.abc.def");
        assertThat(com.basira.gateway.filter.TokenAuthFilter.webSocketToken(h)).isEqualTo("eyJ.abc.def");
        h.set("Sec-WebSocket-Protocol", "other, eyJ.abc.def");
        assertThat(com.basira.gateway.filter.TokenAuthFilter.webSocketToken(h)).isNull();
        h.set("Sec-WebSocket-Protocol", "basira.v1");
        assertThat(com.basira.gateway.filter.TokenAuthFilter.webSocketToken(h)).isNull();
    }

    @Test
    void tokenBucketRefills() {
        var clock = new MutableClock();
        MemoryGatewayStore s = new MemoryGatewayStore(clock);
        for (int i = 0; i < 3; i++) {
            assertThat(s.acquire("k", 3, Duration.ofSeconds(1)).block().allowed()).isTrue();
        }
        GatewayStore.Acquire denied = s.acquire("k", 3, Duration.ofSeconds(1)).block();
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.waitMillis()).isEqualTo(1000);
        clock.now = clock.now.plusMillis(1000);
        assertThat(s.acquire("k", 3, Duration.ofSeconds(1)).block().allowed()).isTrue();
        assertThat(s.acquire("k", 3, Duration.ofSeconds(1)).block().allowed()).isFalse();
    }

    @Test
    void everyGatewayErrorIsTranslated() {
        var codes = ErrorMessages.codesOf(GatewayErrors.class);
        assertThat(codes).hasSize(15);
        assertThat(ErrorMessages.shared().missingTranslations(codes)).isEmpty();
        assertThat(GatewayErrors.status(GatewayErrors.STORE_UNAVAILABLE)).isEqualTo(503);
        assertThat(GatewayErrors.status(GatewayErrors.UPSTREAM_TIMEOUT)).isEqualTo(504);
        assertThat(GatewayErrors.status(GatewayErrors.BAD_UPSTREAM)).isEqualTo(502);
    }

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-15T00:00:00Z");

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
