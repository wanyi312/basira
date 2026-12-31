package com.basira.sdk.iamclient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.security.PermissionDeclaration;
import com.basira.sdk.security.PermissionSnapshot;
import com.basira.sdk.security.SnapshotPermissionResolver;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class IamClientTest {

    /** 可以拨动的时钟。 */
    static final class MutableClock extends Clock {
        volatile Instant now = Instant.parse("2026-12-15T08:00:00Z");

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

        void advance(Duration d) {
            now = now.plus(d);
        }
    }

    record Hit(String method, String path, String auth, String body) {
    }

    HttpServer server;
    IamClient client;
    final MutableClock clock = new MutableClock();
    final List<Hit> hits = new CopyOnWriteArrayList<>();
    final Map<String, Function<Hit, String[]>> routes = new ConcurrentHashMap<>();
    final AtomicInteger tokenSeq = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        client = new IamClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort()), Duration.ofSeconds(2));
        // 默认：每次换取服务令牌返回一个新令牌，有效期 10 分钟
        routes.put("POST /internal/service-token", h -> ok("{\"token\":\"tok-" + tokenSeq.incrementAndGet()
                + "\",\"expires_at\":\"" + clock.instant().plus(Duration.ofMinutes(10)) + "\"}"));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Hit hit = new Hit(ex.getRequestMethod(), ex.getRequestURI().toString(),
                ex.getRequestHeaders().getFirst("Authorization"), body);
        hits.add(hit);
        String key = hit.method() + " " + ex.getRequestURI().getPath();
        Function<Hit, String[]> route = routes.get(key);
        String[] res = route == null ? new String[] {"404", "{\"code\":\"X-NOTFOUND-0001\"}"} : route.apply(hit);
        byte[] bytes = res[1].getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(Integer.parseInt(res[0]), bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    static String[] ok(String data) {
        return new String[] {"200", "{\"code\":\"OK\",\"message\":\"success\",\"data\":" + data + "}"};
    }

    static String[] error(int status, String code) {
        return new String[] {String.valueOf(status), "{\"code\":\"" + code + "\",\"message\":\"x\",\"data\":null}"};
    }

    ServiceTokenProvider tokens() {
        return ServiceTokenProvider.of(client, "basira-biz", "secret", clock);
    }

    long tokenCalls() {
        return hits.stream().filter(h -> h.path().equals("/internal/service-token")).count();
    }

    @Test
    void serviceTokenIsCachedRenewedBeforeExpiryAndKeptWhenRenewalFails() {
        ServiceTokenProvider tokens = tokens();
        assertThat(tokens.get()).isEqualTo("tok-1");
        assertThat(hits.get(0).body()).contains("\"client_id\":\"basira-biz\"").contains("\"client_secret\":\"secret\"");
        clock.advance(Duration.ofMinutes(7));
        assertThat(tokens.get()).isEqualTo("tok-1");
        assertThat(tokenCalls()).isEqualTo(1);
        // 到期前 2 分钟内续期
        clock.advance(Duration.ofMinutes(1).plusSeconds(1));
        assertThat(tokens.get()).isEqualTo("tok-2");

        // 续期失败：旧令牌还有效时继续使用
        routes.put("POST /internal/service-token", h -> error(503, "SDK-SYS-0001"));
        clock.advance(Duration.ofMinutes(9));
        assertThat(tokens.get()).isEqualTo("tok-2");
        // 旧令牌即将过期：抛出异常
        clock.advance(Duration.ofSeconds(55));
        assertThatThrownBy(tokens::get).isInstanceOf(IamClientException.class);
    }

    @Test
    void unauthorizedCallGetsAFreshTokenAndRetriesOnce() {
        routes.put("GET /internal/accounts/ACC-1/authz", h -> "Bearer tok-1".equals(h.auth())
                ? error(401, "IAM-AUTH-0001") : ok("{\"authz_version\":3,\"status\":\"ACTIVE\"}"));
        ServiceTokenProvider tokens = tokens();
        IamClient.AuthzState s = tokens.call(t -> client.authz("ACC-1", t));
        assertThat(s.authzVersion()).isEqualTo(3);
        assertThat(tokenCalls()).isEqualTo(2);
    }

    @Test
    void authzVersionsAreCachedEvictedAndFailClosedWithoutCache() {
        AtomicInteger version = new AtomicInteger(1);
        routes.put("GET /internal/accounts/ACC-1/authz",
                h -> ok("{\"authz_version\":" + version.get() + ",\"status\":\"ACTIVE\"}"));
        routes.put("GET /internal/accounts/ACC-2/authz", h -> ok("{\"authz_version\":4,\"status\":\"DISABLED\"}"));
        routes.put("GET /internal/accounts/ACC-3/authz", h -> ok("{\"authz_version\":-1,\"status\":\"NOT_FOUND\"}"));
        var checker = new RemoteAuthzVersionChecker(client, tokens(), clock, Duration.ofSeconds(60), Duration.ofMinutes(5));

        assertThat(checker.currentVersion("ACC-1")).isEqualTo(1);
        version.set(2);
        assertThat(checker.currentVersion("ACC-1")).isEqualTo(1); // 缓存中
        checker.evict("ACC-1");                                    // 收到 authz-changed 事件
        assertThat(checker.currentVersion("ACC-1")).isEqualTo(2);
        version.set(3);
        clock.advance(Duration.ofSeconds(61));                     // 缓存过期
        assertThat(checker.currentVersion("ACC-1")).isEqualTo(3);

        assertThat(checker.currentVersion("ACC-2")).isEqualTo(-1); // 已停用
        assertThat(checker.currentVersion("ACC-3")).isEqualTo(-1); // 不存在

        // 账号权限服务不可用：5 分钟内的缓存继续使用，没有缓存时拒绝
        routes.put("GET /internal/accounts/ACC-1/authz", h -> error(503, "SDK-SYS-0001"));
        routes.put("GET /internal/accounts/ACC-9/authz", h -> error(503, "SDK-SYS-0001"));
        clock.advance(Duration.ofSeconds(61));
        assertThat(checker.currentVersion("ACC-1")).isEqualTo(3);
        assertThatThrownBy(() -> checker.currentVersion("ACC-9"))
                .isInstanceOfSatisfying(BasiraException.class,
                        e -> assertThat(e.errorCode()).isEqualTo(SdkErrors.IAM_UNAVAILABLE));
        clock.advance(Duration.ofMinutes(5));
        assertThatThrownBy(() -> checker.currentVersion("ACC-1")).isInstanceOf(BasiraException.class);
    }

    @Test
    void snapshotsArePulledIncrementallyAndRefresherReportsLoaded() {
        routes.put("GET /internal/permission-snapshot", h -> h.path().endsWith("since_version=0")
                ? ok("{\"version\":5,\"role_permissions\":{\"ORG-1:REVIEWER\":[\"biz.report:submit\"]}}")
                : ok("null"));
        ServiceTokenProvider tokens = tokens();
        var resolver = new SnapshotPermissionResolver(since -> tokens.call(t -> client.permissionSnapshot(since, t)));
        var refresher = new PermissionSnapshotRefresher(resolver, Duration.ofSeconds(30));
        assertThat(refresher.isLoaded()).isFalse();
        assertThat(resolver.permissionsOf(List.of("ORG-1:REVIEWER"))).isEmpty(); // 加载前没有任何权限
        assertThat(refresher.refreshQuietly()).isTrue();
        assertThat(refresher.isLoaded()).isTrue();
        assertThat(resolver.permissionsOf(List.of("ORG-1:REVIEWER"))).containsExactly("biz.report:submit");
        // 已是最新版本：保持本地快照
        assertThat(refresher.refreshQuietly()).isTrue();
        assertThat(resolver.version()).isEqualTo(5);
        assertThat(hits.get(hits.size() - 1).path()).endsWith("since_version=5");
        // 拉取失败不抛异常，保留已有快照
        routes.put("GET /internal/permission-snapshot", h -> error(503, "SDK-SYS-0001"));
        assertThat(refresher.refreshQuietly()).isFalse();
        assertThat(resolver.permissionsOf(List.of("ORG-1:REVIEWER"))).containsExactly("biz.report:submit");
        refresher.close();
    }

    @Test
    void registrarSendsOnlyThisServicesPermissions() {
        routes.put("POST /internal/permissions/register", h -> ok("{\"snapshot_version\":7}"));
        AtomicInteger after = new AtomicInteger();
        var registrar = new PermissionRegistrar(client, tokens(), "basira-biz", List.of(
                new PermissionDeclaration("biz.report:submit", "提交报告", "ORG", true, false, List.of("REVIEWER")),
                new PermissionDeclaration("data.public:write", "写公共数据", "PLATFORM", false, true)),
                after::incrementAndGet);
        assertThat(registrar.declarations()).extracting(PermissionDeclaration::code).containsExactly("biz.report:submit");
        assertThat(registrar.registerOnce()).isEqualTo(7);
        assertThat(registrar.isRegistered()).isTrue();
        assertThat(after.get()).isEqualTo(1);
        Hit reg = hits.stream().filter(h -> h.path().equals("/internal/permissions/register")).findFirst().orElseThrow();
        assertThat(reg.auth()).isEqualTo("Bearer tok-1");
        assertThat(reg.body()).contains("\"code\":\"biz.report:submit\"").contains("\"org_grantable\":true")
                .contains("\"preset_roles\":[\"REVIEWER\"]").doesNotContain("data.public");
        assertThat(PermissionRegistrar.prefixOf("data-service")).isEqualTo("data.");
    }

    @Test
    void eventsEvictCachesAndTriggerSnapshotRefresh() {
        AtomicInteger version = new AtomicInteger(1);
        routes.put("GET /internal/accounts/ACC-1/authz",
                h -> ok("{\"authz_version\":" + version.get() + ",\"status\":\"ACTIVE\"}"));
        var checker = new RemoteAuthzVersionChecker(client, tokens(), clock, Duration.ofSeconds(60), Duration.ofMinutes(5));
        checker.currentVersion("ACC-1");
        version.set(2);
        IamEventHandler handler = new IamEventHandler(checker, null);
        handler.handle("{\"type\":\"iam.account.authz-changed\",\"data\":{\"account_id\":\"ACC-1\"}}");
        assertThat(checker.currentVersion("ACC-1")).isEqualTo(2);
        // 格式错误、无关事件、缺少对应缓存时都忽略
        handler.handle("not json");
        handler.handle("{\"type\":\"iam.org.created\",\"data\":{}}");
        handler.handle("{\"type\":\"iam.permission.snapshot-changed\",\"data\":{\"version\":9}}");
    }

    @Test
    void networkErrorsBecomeIamClientExceptions() {
        server.stop(0);
        assertThatThrownBy(() -> client.authz("ACC-1", "t"))
                .isInstanceOfSatisfying(IamClientException.class, e -> assertThat(e.httpStatus()).isZero());
        assertThat(PermissionSnapshot.empty().version()).isZero();
    }

    /** 各服务权限点前缀与 permissions.yml 一致（模型引擎为 me.，2026-12-17 发现此前全部被过滤、从未注册）。 */
    @org.junit.jupiter.api.Test
    void servicePermissionPrefixes() {
        org.assertj.core.api.Assertions.assertThat(PermissionRegistrar.prefixOf("basira-model")).isEqualTo("me.");
        org.assertj.core.api.Assertions.assertThat(PermissionRegistrar.prefixOf("basira-biz")).isEqualTo("biz.");
        org.assertj.core.api.Assertions.assertThat(PermissionRegistrar.prefixOf("basira-ntf")).isEqualTo("ntf.");
        org.assertj.core.api.Assertions.assertThat(PermissionRegistrar.prefixOf("basira-source")).isEqualTo("source.");
        org.assertj.core.api.Assertions.assertThat(PermissionRegistrar.prefixOf("basira-iam")).isEqualTo("iam.");
    }
}
