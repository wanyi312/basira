package com.basira.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.gateway.config.RecordingAuditSender;
import com.basira.gateway.ratelimit.GatewayStore;
import com.basira.gateway.ratelimit.MemoryGatewayStore;
import com.basira.sdk.core.crypto.TokenSigner;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.springframework.test.web.reactive.server.WebTestClient.ResponseSpec;

/** 端到端：真实启动网关，下游和公钥接口由 {@link StubDownstream} 模拟。对应《API网关详细设计》第 9 章。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayFlowTest {

    static final String ORIGIN = "https://wb.test";
    static final RSAKey KEY;
    static final RSAKey OTHER_KEY;
    static final StubDownstream STUB;
    static final java.nio.file.Path DYNAMIC;

    static {
        try {
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
            OTHER_KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
            STUB = new StubDownstream(KEY);
            DYNAMIC = java.nio.file.Files.createTempFile("gateway-dynamic", ".yml");
            java.nio.file.Files.delete(DYNAMIC); // 启动时文件不存在
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("basira.gateway.jwks-uri", () -> STUB.uri() + "/.well-known/jwks.json");
        r.add("basira.gateway.dynamic-config", DYNAMIC::toString);
        for (String svc : List.of("iam", "biz", "ntf", "audit", "model", "source", "data")) {
            r.add("basira.gateway.services." + svc + ".uri", STUB::uri);
        }
        // 端口 1 上没有服务：模拟下游不可达
        r.add("basira.gateway.services.dead.uri", () -> "http://127.0.0.1:" + closedPort());
        r.add("basira.gateway.services.nodns.uri", () -> "http://no-such-service.invalid");
        r.add("basira.gateway.services.nodns.workbench-paths", () -> "/**");
        r.add("basira.gateway.services.dead.workbench-paths", () -> "/**");
        r.add("basira.gateway.services.biz.timeouts[0].paths", () -> "/overview/**");
        r.add("basira.gateway.services.biz.timeouts[0].timeout", () -> "1s");
    }

    static int closedPort() {
        try (var s = new java.net.ServerSocket(0)) {
            return s.getLocalPort();
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Autowired WebTestClient web;
    @Autowired GatewayStore store;
    @Autowired com.basira.gateway.audit.GatewayAudit.Sender auditSender;

    MemoryGatewayStore memory() {
        return (MemoryGatewayStore) store;
    }

    List<String> audits() {
        return ((RecordingAuditSender) auditSender).events();
    }

    @BeforeEach
    void reset() {
        STUB.reset();
        memory().clear();
        memory().setDown(false);
        audits().clear();
    }

    @AfterAll
    static void stop() {
        STUB.server.stop(0);
    }

    // ---------- 令牌 ----------

    static String token(Map<String, Object> overrides) {
        return token(KEY, overrides);
    }

    static String token(RSAKey key, Map<String, Object> overrides) {
        Instant now = Instant.now();
        Map<String, Object> c = new HashMap<>();
        c.put("iss", "basira-iam");
        c.put("sub", "ACC-1");
        c.put("jti", "JTI-" + now.toEpochMilli());
        c.put("sid", "SES-1");
        c.put("acct_type", "ORG");
        c.put("org_id", "ORG-A");
        c.put("org_type", "TENANT");
        c.put("roles", List.of("ORG-A:ANALYST"));
        c.put("authz_ver", 1);
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plusSeconds(900)));
        c.putAll(overrides);
        c.values().removeIf(v -> v == null);
        return new TokenSigner(key).sign(c);
    }

    static final String MEMBER = token(Map.of());
    static final String ORG_ADMIN = token(Map.of("sub", "ACC-2", "sid", "SES-2", "roles", List.of("ORG-A:ORG_ADMIN")));

    ResponseSpec get(String path, String token) {
        return web.get().uri(path).headers(h -> {
            if (token != null) {
                h.setBearerAuth(token);
            }
        }).exchange();
    }

    static void code(ResponseSpec r, int status, String code) {
        r.expectStatus().isEqualTo(status).expectBody().jsonPath("$.code").isEqualTo(code)
                .jsonPath("$.trace_id").isNotEmpty();
    }

    // ---------- 白名单 ----------

    @Test
    void onlyListedPathsAreForwarded() {
        get("/api/biz/alerts/ALT-1", MEMBER).expectStatus().isOk();
        assertThat(STUB.last().path()).isEqualTo("/alerts/ALT-1");
        // 作业的重新处理（工作台“重新处理”按钮）：路径不带斜杠，需单独列出
        get("/api/model/jobs:reprocess", MEMBER).expectStatus().isOk();
        assertThat(STUB.last().path()).isEqualTo("/jobs:reprocess");
        get("/api/model/jobs/JOB-1", MEMBER).expectStatus().isOk();
        assertThat(STUB.last().path()).isEqualTo("/jobs/JOB-1");
        // 同步能力只开放翻译、摘要
        get("/api/model/v1/summarize", MEMBER).expectStatus().isOk();
        assertThat(STUB.last().path()).isEqualTo("/v1/summarize");
        get("/api/model/v1/translate", MEMBER).expectStatus().isOk();
        assertThat(STUB.last().path()).isEqualTo("/v1/translate");

        STUB.reset();
        code(get("/api/biz/not-listed", MEMBER), 404, "GW-NOTFOUND-0001");
        code(get("/api/iam/internal/service-token", null), 404, "GW-NOTFOUND-0001");
        code(get("/api/model/v1/embed", MEMBER), 404, "GW-NOTFOUND-0001");
        code(get("/api/model/v1/copilot", MEMBER), 404, "GW-NOTFOUND-0001");
        code(get("/api/unknown/x", MEMBER), 404, "GW-NOTFOUND-0001");
        code(get("/api/biz/alerts/%2e%2e/internal/x", MEMBER), 404, "GW-NOTFOUND-0001");
        code(get("/api/biz/alerts/..%2finternal", MEMBER), 404, "GW-NOTFOUND-0001");
        code(get("/api/biz/alerts;x=1/ALT-1", MEMBER), 404, "GW-NOTFOUND-0001");
        code(get("/somewhere", null), 404, "GW-NOTFOUND-0001");
        assertThat(STUB.received).isEmpty();
    }

    // ---------- 配置热更新、自定义指标 ----------

    @Autowired com.basira.gateway.config.DynamicConfigReloader reloader;
    @Autowired com.basira.gateway.audit.GatewayMetrics metrics;

    @Test
    void routesAndRateLimitsReloadFromFile() throws Exception {
        code(get("/api/hot/x", MEMBER), 404, "GW-NOTFOUND-0001");
        assertThat(metrics.registry().find("basira.gateway.rejected")
                .tag("code", "GW-NOTFOUND-0001").counter().count()).isPositive();
        // 新增一个服务和一条限流规则
        java.nio.file.Files.writeString(DYNAMIC, """
                basira:
                  gateway:
                    services:
                      hot:
                        # 占位符与 application.yml 中的写法相同，重新绑定时要解析
                        uri: ${HOT_TEST_URI_UNSET:%s}
                        workbench-paths: ["/x", "/limited"]
                    rate-limits:
                      - {name: hot-limit, key: ACCOUNT, paths: ["/api/hot/limited"], rate: 1, period: 1h}
                """.formatted(STUB.uri()));
        assertThat(reloader.check()).isTrue();
        assertThat(reloader.check()).isFalse(); // 内容没变
        get("/api/hot/x", MEMBER).expectStatus().isOk();
        assertThat(STUB.last().path()).isEqualTo("/x");
        get("/api/hot/limited", MEMBER).expectStatus().isOk();
        code(get("/api/hot/limited", MEMBER), 429, "GW-LIMIT-0001");
        assertThat(metrics.registry().find("basira.gateway.rate_limited")
                .tag("rule", "hot-limit").counter().count()).isEqualTo(1.0);
        // 原有配置不受影响
        get("/api/biz/alerts/ALT-1", MEMBER).expectStatus().isOk();
        // 不合法的配置不生效，保留上一次的配置
        java.nio.file.Files.writeString(DYNAMIC, """
                basira:
                  gateway:
                    rate-limits:
                      - {name: broken, paths: ["/api/hot/x"], rate: 0}
                """);
        assertThat(reloader.check()).isFalse();
        get("/api/hot/x", MEMBER).expectStatus().isOk();
        java.nio.file.Files.writeString(DYNAMIC, """
                basira:
                  gateway:
                    services:
                      hot: {uri: "${NO_SUCH_PLACEHOLDER}", workbench-paths: ["/x"]}
                """);
        assertThat(reloader.check()).isFalse();
        get("/api/hot/x", MEMBER).expectStatus().isOk();
        // 清空文件：回到启动时的配置，文件中的服务和路由随之移除
        java.nio.file.Files.writeString(DYNAMIC, "# empty\n");
        assertThat(reloader.check()).isTrue();
        code(get("/api/hot/x", MEMBER), 404, "GW-NOTFOUND-0001");
    }

    // ---------- 令牌校验 ----------

    @Test
    void badTokensAreRejected() {
        code(get("/api/biz/alerts", null), 401, "GW-AUTH-0001");
        code(get("/api/biz/alerts", "not-a-jwt"), 401, "GW-AUTH-0001");
        code(get("/api/biz/alerts", token(OTHER_KEY, Map.of())), 401, "GW-AUTH-0001");
        code(get("/api/biz/alerts", token(Map.of("iss", "someone-else"))), 401, "GW-AUTH-0001");
        Instant past = Instant.now().minusSeconds(3600);
        code(get("/api/biz/alerts", token(Map.of("iat", Date.from(past), "exp", Date.from(past.plusSeconds(900))))),
                401, "GW-AUTH-0002");
        assertThat(STUB.received).isEmpty();
    }

    @Test
    void serviceTokensAreRejectedAndAudited() {
        String svc = token(Map.of("sub", "svc:basira-biz", "acct_type", "SERVICE", "org_id", "PLATFORM",
                "svc_perms", List.of("data.public:write")));
        code(get("/api/biz/alerts", svc), 401, "GW-AUTH-0003");
        assertThat(audits()).singleElement().asString()
                .contains("gateway.service-token.rejected").contains("\"level\":\"SECURITY\"");
        assertThat(STUB.received).isEmpty();
    }

    @Test
    void revokedSessionsAreRejectedAndStoreOutageFailsClosed() {
        memory().revoke("SES-1");
        code(get("/api/biz/alerts", MEMBER), 401, "GW-AUTH-0004");
        get("/api/biz/alerts", ORG_ADMIN).expectStatus().isOk();

        memory().setDown(true);
        code(get("/api/biz/alerts", ORG_ADMIN), 503, "GW-SYS-0003");
        // 公开接口不需要查吊销名单；限流存储不可用时放行
        web.post().uri("/api/iam/auth/login").header("Origin", ORIGIN).header("X-Basira-Client", "web")
                .contentType(MediaType.APPLICATION_JSON).bodyValue("{}").exchange().expectStatus().isOk();
    }

    @Test
    void tokenProbingIsAuditedOncePerMinute() {
        for (int i = 0; i < 25; i++) {
            get("/api/biz/alerts", "garbage-" + i).expectStatus().isUnauthorized();
        }
        assertThat(audits()).singleElement().asString().contains("gateway.token.probing")
                // 审计服务的格式要求：actor.type 不超过 8 个字符、actor.id 必填（原来的 ANONYMOUS 被拒收）
                .contains("\"type\":\"ANON\"").contains("\"id\":\"anonymous\"");
    }

    // ---------- 请求头与响应头 ----------

    @Test
    void spoofedHeadersNeverReachDownstream() {
        web.get().uri("/api/biz/alerts").headers(h -> {
            h.setBearerAuth(MEMBER);
            h.set("X-Org-Id", "ORG-B");
            h.set("X-Basira-Org", "ORG-B");
            h.set("X-User-Id", "ACC-9");
            h.set("X-Forwarded-For", "1.2.3.4");
            h.set("X-Trace-Id", "spoofed");
            h.set("Accept-Language", "ar");
        }).exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("X-Content-Type-Options", "nosniff")
                .expectHeader().valueEquals("X-Frame-Options", "DENY")
                .expectHeader().valueEquals("Cache-Control", "no-store")
                .expectHeader().doesNotExist("Server")
                .expectHeader().doesNotExist("Strict-Transport-Security");
        var r = STUB.last();
        assertThat(r.header("X-Org-Id")).isNull();
        assertThat(r.header("X-Basira-Org")).isNull();
        assertThat(r.header("X-User-Id")).isNull();
        assertThat(r.header("X-Forwarded-For")).isEqualTo("127.0.0.1");
        assertThat(r.header("X-Trace-Id")).hasSize(32).isNotEqualTo("spoofed");
        assertThat(r.header("traceparent")).contains(r.header("X-Trace-Id"));
        assertThat(r.header("Authorization")).isEqualTo("Bearer " + MEMBER); // 原样转发，下游再次校验
        assertThat(r.header("Accept-Language")).isEqualTo("ar");
    }

    @Test
    void errorsFollowAcceptLanguage() {
        web.get().uri("/api/biz/alerts").header("Accept-Language", "en-US,en;q=0.9").exchange()
                .expectStatus().isUnauthorized().expectBody().jsonPath("$.message")
                .isEqualTo("Your session is no longer valid. Please sign in again.");
        web.get().uri("/api/biz/alerts").exchange()
                .expectBody().jsonPath("$.message").isEqualTo("登录已失效，请重新登录");
    }

    // ---------- 管理类接口 ----------

    @Test
    void adminPathsNeedAnAdminRole() {
        code(get("/api/iam/orgs", MEMBER), 403, "GW-PERM-0002");
        code(get("/api/biz/admin/ontology", MEMBER), 403, "GW-PERM-0002");
        get("/api/iam/orgs", ORG_ADMIN).expectStatus().isOk();
        String sys = token(Map.of("sub", "ACC-3", "sid", "SES-3", "acct_type", "PLATFORM", "org_id", "PLATFORM",
                "roles", List.of("ROLE-SYS_ADMIN")));
        get("/api/audit/records", sys).expectStatus().isOk();
        assertThat(STUB.last().path()).isEqualTo("/records");
    }

    // ---------- refresh_token Cookie ----------

    static final String LOGIN_RESPONSE = """
            {"code":"OK","data":{"step":"DONE","tokens":{"access_token":"AT","access_expires_at":"2099-01-01T00:00:00Z",
             "refresh_token":"RT-SECRET","session_expires_at":"%s"}}}""";

    ResponseSpec post(String path, String body, boolean browser, String cookie) {
        return web.post().uri(path).headers(h -> {
            if (browser) {
                h.set("Origin", ORIGIN);
                h.set("X-Basira-Client", "web");
            }
            if (cookie != null) {
                h.add(HttpHeaders.COOKIE, "basira_rt=" + cookie);
            }
        }).contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange();
    }

    @Test
    void loginMovesRefreshTokenIntoCookie() {
        String exp = Instant.now().plusSeconds(3600).toString();
        STUB.handlers.put("/auth/login", r -> StubDownstream.Reply.ok(LOGIN_RESPONSE.formatted(exp)));
        var result = post("/api/iam/auth/login", "{\"employee_no\":\"E1\",\"password\":\"p\"}", true, null)
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.data.tokens.access_token").isEqualTo("AT")
                .jsonPath("$.data.tokens.refresh_token").doesNotExist()
                .returnResult();
        assertThat(new String(result.getResponseBody())).doesNotContain("RT-SECRET");
        ResponseCookie c = result.getResponseCookies().getFirst("basira_rt");
        assertThat(c).isNotNull();
        assertThat(c.getValue()).isEqualTo("RT-SECRET");
        assertThat(c.isHttpOnly()).isTrue();
        assertThat(c.isSecure()).isTrue();
        assertThat(c.getSameSite()).isEqualTo("Strict");
        assertThat(c.getPath()).isEqualTo("/api/iam/auth");
        assertThat(c.getMaxAge().getSeconds()).isBetween(3500L, 3600L);
        assertThat(STUB.last().header("X-Basira-Client")).isNull();
    }

    @Test
    void refreshUsesCookieAndNeedsBrowserHeaders() {
        code(post("/api/iam/auth/refresh", "", false, "RT-OLD"), 403, "GW-PERM-0003");
        code(web.post().uri("/api/iam/auth/refresh").header("Origin", "https://evil.test")
                .header("X-Basira-Client", "web").header(HttpHeaders.COOKIE, "basira_rt=RT-OLD").exchange(),
                403, "GW-PERM-0003");
        code(post("/api/iam/auth/refresh", "", true, null), 401, "GW-AUTH-0001");
        assertThat(STUB.received).isEmpty();

        String exp = Instant.now().plusSeconds(3600).toString();
        STUB.handlers.put("/auth/refresh", r -> StubDownstream.Reply.ok("""
                {"code":"OK","data":{"access_token":"AT2","refresh_token":"RT-NEW","session_expires_at":"%s"}}"""
                .formatted(exp)));
        var result = post("/api/iam/auth/refresh", "{\"refresh_token\":\"from-js\"}", true, "RT-OLD")
                .expectStatus().isOk()
                .expectBody().jsonPath("$.data.access_token").isEqualTo("AT2")
                .jsonPath("$.data.refresh_token").doesNotExist().returnResult();
        assertThat(STUB.last().body()).isEqualTo("{\"refresh_token\":\"RT-OLD\"}");
        assertThat(result.getResponseCookies().getFirst("basira_rt").getValue()).isEqualTo("RT-NEW");

        // 刷新令牌已失效：清除 Cookie
        STUB.handlers.put("/auth/refresh", r -> new StubDownstream.Reply(401,
                "{\"code\":\"IAM-AUTH-0005\",\"message\":\"x\",\"data\":null}", Map.of(), 0));
        var failed = post("/api/iam/auth/refresh", "", true, "RT-NEW").expectStatus().isUnauthorized()
                .expectBody().returnResult();
        assertThat(failed.getResponseCookies().getFirst("basira_rt").getMaxAge()).isZero();
    }

    @Test
    void delegationTokenNeverCarriesRefreshTokenOrTouchesCookie() {
        String sys = token(Map.of("sub", "ACC-3", "sid", "SES-3", "acct_type", "PLATFORM", "org_id", "PLATFORM",
                "roles", List.of("ROLE-SYS_ADMIN")));
        STUB.handlers.put("/delegations/DLG-1/token", r -> StubDownstream.Reply.ok("""
                {"code":"OK","data":{"access_token":"DAT","refresh_token":"DLG-RT","session_expires_at":"2099-01-01T00:00:00Z"}}"""));
        var result = web.post().uri("/api/iam/delegations/DLG-1/token").header("Origin", ORIGIN).header("X-Basira-Client", "web")
                .header(HttpHeaders.COOKIE, "basira_rt=OWN").headers(h -> h.setBearerAuth(sys)).exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.data.access_token").isEqualTo("DAT")
                .jsonPath("$.data.refresh_token").doesNotExist().returnResult();
        assertThat(new String(result.getResponseBody())).doesNotContain("DLG-RT");
        // 本人会话的 Cookie 不能被覆盖
        assertThat(result.getResponseCookies().getFirst("basira_rt")).isNull();
    }

    @Test
    void logoutAlwaysClearsCookie() {
        STUB.handlers.put("/auth/logout", r -> new StubDownstream.Reply(401,
                "{\"code\":\"SDK-AUTH-0001\",\"message\":\"x\",\"data\":null}", Map.of(), 0));
        var result = web.post().uri("/api/iam/auth/logout").header("Origin", ORIGIN).header("X-Basira-Client", "web")
                .header(HttpHeaders.COOKIE, "basira_rt=RT").headers(h -> h.setBearerAuth(MEMBER)).exchange()
                .expectStatus().isUnauthorized().expectBody().returnResult();
        ResponseCookie c = result.getResponseCookies().getFirst("basira_rt");
        assertThat(c.getValue()).isEmpty();
        assertThat(c.getMaxAge()).isZero();
        assertThat(STUB.last().header("Authorization")).isEqualTo("Bearer " + MEMBER);
    }

    // ---------- 限流 ----------

    @Test
    void loginIsRateLimitedPerIp() {
        for (int i = 0; i < 20; i++) {
            post("/api/iam/auth/login", "{}", true, null).expectStatus().isOk();
        }
        var r = post("/api/iam/auth/login", "{}", true, null);
        r.expectHeader().exists("Retry-After");
        code(r, 429, "GW-LIMIT-0001");
        assertThat(STUB.received).hasSize(20);
    }

    @Autowired com.basira.gateway.route.RouteCatalog routes;

    /** 第一期新增的工作台接口都在实际配置中放行（路径模式按段匹配，“:动作”是另一个段）。 */
    @Test
    void phaseOneWorkbenchEndpointsAreRouted() {
        for (String p : List.of("/api/biz/alert-rules:dry-run", "/api/biz/copilot", "/api/biz/copilot/sessions/S1",
                "/api/biz/reports/RPT-1/draft", "/api/biz/geo-layers/gnss_degradation", "/api/biz/geo-layers/gnss_degradation/days",
                "/api/source/searches", "/api/source/searches/SRCH-1", "/api/source/search-sources",
                "/api/model/voiceprints", "/api/model/voiceprints/VP-1:revoke",
                "/api/biz/risk", "/api/biz/risk/assets", "/api/biz/risk/summary")) {
            assertThat(routes.match(p)).as(p).get().extracting(com.basira.gateway.route.RouteCatalog.Match::group)
                    .isEqualTo(com.basira.gateway.route.RouteGroup.WORKBENCH);
        }
        assertThat(routes.match("/api/data/geo-layers/gnss_degradation")).isEmpty(); // 数据服务不直接对工作台开放
    }

    @Test
    void copilotIsLimitedPerAccount() {
        for (int i = 0; i < 10; i++) {
            web.post().uri("/api/biz/copilot/ask").headers(h -> h.setBearerAuth(MEMBER)).exchange()
                    .expectStatus().isOk();
        }
        code(web.post().uri("/api/biz/copilot/ask").headers(h -> h.setBearerAuth(MEMBER)).exchange(),
                429, "GW-LIMIT-0003");
        // 其他账号不受影响
        web.post().uri("/api/biz/copilot/ask").headers(h -> h.setBearerAuth(ORG_ADMIN)).exchange()
                .expectStatus().isOk();
    }

    // ---------- 下游故障 ----------

    @Test
    void downstreamFailuresBecomeGatewayErrors() {
        code(get("/api/dead/anything", MEMBER), 503, "GW-SYS-0002");
        code(get("/api/nodns/anything", MEMBER), 503, "GW-SYS-0002");

        STUB.handlers.put("/overview/summary", r -> new StubDownstream.Reply(200, "{}", Map.of(), 2500));
        code(get("/api/biz/overview/summary", MEMBER), 504, "GW-SYS-0004");

        // 下游自己的错误响应原样转发
        STUB.handlers.put("/alerts/ALT-404", r -> new StubDownstream.Reply(404,
                "{\"code\":\"BIZ-NOTFOUND-0001\",\"message\":\"预警不存在\",\"data\":null}", Map.of(), 0));
        get("/api/biz/alerts/ALT-404", MEMBER).expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("BIZ-NOTFOUND-0001")
                .jsonPath("$.message").isEqualTo("预警不存在");
    }
}
