package com.basira.sdk.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Delegation;
import com.basira.sdk.context.OrgType;
import com.basira.sdk.core.crypto.JwksSource;
import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.core.crypto.TokenVerifier;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class SecurityTest {

    static RSAKey key;
    static TokenVerifier verifier;

    @BeforeAll
    static void keys() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k1").generate();
        JwksSource jwks = new JwksSource() {
            public JWKSet current() {
                return new JWKSet(key.toPublicJWK());
            }

            public JWKSet refresh() {
                return current();
            }
        };
        verifier = new TokenVerifier(jwks, "basira-iam", Clock.systemUTC());
    }

    @AfterEach
    void clear() {
        ContextHolder.clear();
    }

    static Map<String, Object> userClaims(String sid, int authzVer) {
        Map<String, Object> c = new HashMap<>();
        c.put("iss", "basira-iam");
        c.put("sub", "ACC-1");
        c.put("sid", sid);
        c.put("org_id", "ORG-A");
        c.put("org_type", "TENANT");
        c.put("acct_type", "ORG");
        c.put("roles", List.of("ROLE-MEMBER"));
        c.put("authz_ver", authzVer);
        c.put("exp", Date.from(Instant.now().plusSeconds(600)));
        return c;
    }

    static ContextFactory factory(Set<String> revoked, int currentAuthzVer) {
        return new ContextFactory(revoked::contains, acc -> currentAuthzVer,
                roles -> roles.contains("ROLE-MEMBER") ? Set.of("biz.report:submit") : Set.of());
    }

    @Test
    void userContextGetsPermissionsFromRolesAndIgnoresOrgHeader() {
        BasiraContext ctx = factory(Set.of(), 3).build(userClaims("SES-1", 3), "t", "1.2.3.4", "ORG-EVIL");
        assertThat(ctx.orgId()).isEqualTo("ORG-A");
        assertThat(ctx.orgType()).isEqualTo(OrgType.TENANT);
        assertThat(ctx.permissions()).containsExactly("biz.report:submit");
    }

    @Test
    void revokedSessionAndStaleAuthzVersionAreRejected() {
        assertThatThrownBy(() -> factory(Set.of("SES-1"), 3).build(userClaims("SES-1", 3), "t", null, null))
                .extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.SESSION_REVOKED);
        assertThatThrownBy(() -> factory(Set.of(), 4).build(userClaims("SES-1", 3), "t", null, null))
                .extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.AUTHZ_CHANGED);
        assertThatThrownBy(() -> factory(Set.of(), -1).build(userClaims("SES-1", 3), "t", null, null))
                .extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.SESSION_REVOKED);
    }

    @Test
    void serviceTokenUsesOrgHeaderAndOwnPermissions() {
        Map<String, Object> c = Map.of("sub", "model-engine", "acct_type", "SERVICE",
                "svc_perms", List.of("data.machine:write"));
        BasiraContext ctx = factory(Set.of(), 0).build(c, "t", null, "ORG-B");
        assertThat(ctx.isService()).isTrue();
        assertThat(ctx.orgId()).isEqualTo("ORG-B");
        assertThat(ctx.permissions()).containsExactly("data.machine:write");
        assertThat(factory(Set.of(), 0).build(c, "t", null, null).orgId()).isEqualTo("PLATFORM");
    }

    @Test
    void delegationClaimDefaultsToReadOnly() {
        Map<String, Object> c = userClaims("SES-1", 1);
        c.put("dlg", Map.of("grant_id", "DLG-1", "home_org", "PLATFORM", "scope", Map.of("resources", List.of("alert"))));
        TokenClaims t = TokenClaims.from(c);
        assertThat(t.delegation().readOnly()).isTrue();
        assertThat(t.delegation().allowsResource("alert")).isTrue();
        assertThat(t.delegation().allowsResource("report")).isFalse();
    }

    // ---- 切面 ----

    public static class ReportApi {
        @RequirePermission("biz.report:submit")
        public String submit() {
            return "ok";
        }

        @ServiceOnly("notification-service")
        public String internalSnapshot() {
            return "snapshot";
        }
    }

    private ReportApi proxied(List<String> denials) {
        AspectJProxyFactory f = new AspectJProxyFactory(new ReportApi());
        f.setProxyTargetClass(true);
        f.addAspect(new PermissionAspect(List.of((ctx, perm, reason) -> denials.add(perm + ":" + reason))));
        return f.getProxy();
    }

    @Test
    void permissionAspectAllowsDeniesAndReportsDenials() {
        List<String> denials = new ArrayList<>();
        ReportApi api = proxied(denials);
        ContextHolder.set(user(Set.of("biz.report:submit"), null));
        assertThat(api.submit()).isEqualTo("ok");

        ContextHolder.set(user(Set.of(), null));
        assertThatThrownBy(api::submit).extracting(e -> ((BasiraException) e).errorCode())
                .isEqualTo(SdkErrors.PERMISSION_DENIED);
        assertThat(denials).containsExactly("biz.report:submit:missing permission");

        // 代管会话：有权限点但资源不在授权范围内
        ContextHolder.set(user(Set.of("biz.report:submit"), new Delegation("DLG-1", "PLATFORM", true, Set.of("alert"), Set.of())));
        assertThatThrownBy(api::submit).extracting(e -> ((BasiraException) e).errorCode())
                .isEqualTo(SdkErrors.DELEGATION_SCOPE);

        ContextHolder.clear();
        assertThatThrownBy(api::submit).extracting(e -> ((BasiraException) e).errorCode())
                .isEqualTo(SdkErrors.NO_ORG_CONTEXT);
    }

    @Test
    void serviceOnlyRejectsUsersAndOtherServices() {
        ReportApi api = proxied(new ArrayList<>());
        ContextHolder.set(BasiraContext.service("notification-service", "ORG-A", Set.of(), "t"));
        assertThat(api.internalSnapshot()).isEqualTo("snapshot");
        ContextHolder.set(BasiraContext.service("business-service", "ORG-A", Set.of(), "t"));
        assertThatThrownBy(api::internalSnapshot).isInstanceOf(BasiraException.class);
        ContextHolder.set(user(Set.of("biz.report:submit"), null));
        assertThatThrownBy(api::internalSnapshot).isInstanceOf(BasiraException.class);
    }

    private static BasiraContext user(Set<String> perms, Delegation dlg) {
        return new BasiraContext("t", com.basira.sdk.context.ActorType.USER, "ACC-1", "ORG-A", OrgType.TENANT,
                Set.of(), perms, dlg, "SES-1", null);
    }

    // ---- 权限声明 ----

    public static class Undeclared {
        @RequirePermission("biz.report:approvee")
        public void typo() {
        }
    }

    @Test
    void startupFailsWhenAnnotatedPermissionIsNotDeclared() {
        PermissionDeclarations decl = PermissionDeclarations.loadFromClasspath(getClass().getClassLoader());
        assertThat(decl.isDeclared("biz.report:submit")).isTrue();

        try (var ok = new AnnotationConfigApplicationContext()) {
            ok.registerBean(ReportApi.class);
            ok.registerBean(PermissionDeclarationVerifier.class, () -> new PermissionDeclarationVerifier(ok, decl));
            ok.refresh();
        }
        var bad = new AnnotationConfigApplicationContext();
        bad.registerBean(Undeclared.class);
        bad.registerBean(PermissionDeclarationVerifier.class, () -> new PermissionDeclarationVerifier(bad, decl));
        assertThatThrownBy(bad::refresh).hasMessageContaining("biz.report:approvee");
        assertThatThrownBy(() -> new PermissionDeclaration("biz.x:y", "n", "PLATFORM", true, false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    // ---- 过滤器 ----

    @Test
    void filterSetsContextForValidTokenAndRejectsMissingOrForgedTokens() throws Exception {
        var filter = new BasiraAuthenticationFilter(verifier, factory(Set.of(), 3), List.of("/auth/**"), new ObjectMapper());
        String token = new TokenSigner(key).sign(userClaims("SES-1", 3));

        AtomicReference<String> seenOrg = new AtomicReference<>();
        var req = new MockHttpServletRequest("GET", "/reports");
        req.addHeader("Authorization", "Bearer " + token);
        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain(new jakarta.servlet.http.HttpServlet() {
            @Override
            protected void service(jakarta.servlet.http.HttpServletRequest r, jakarta.servlet.http.HttpServletResponse s) {
                seenOrg.set(ContextHolder.require().orgId());
            }
        }));
        assertThat(seenOrg.get()).isEqualTo("ORG-A");
        assertThat(ContextHolder.current()).isEmpty();

        var noToken = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET", "/reports"), noToken, new MockFilterChain());
        assertThat(noToken.getStatus()).isEqualTo(401);
        assertThat(noToken.getContentAsString()).contains("IAM-AUTH-0001").contains("trace_id");

        var publicResp = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        filter.doFilter(new MockHttpServletRequest("POST", "/auth/login"), publicResp, chain);
        assertThat(chain.getRequest()).isNotNull();

        var forged = new MockHttpServletRequest("GET", "/reports");
        forged.addHeader("Authorization", "Bearer " + token.substring(0, token.length() - 4) + "AAAA");
        var forgedResp = new MockHttpServletResponse();
        filter.doFilter(forged, forgedResp, new MockFilterChain());
        assertThat(forgedResp.getStatus()).isEqualTo(401);
    }

    /**
     * {@code X-Basira-*} 请求头只对服务令牌生效：用户令牌即使带上 {@code X-Basira-Org-Id}（网关会删除，这里是第二道防线），
     * 组织仍取自令牌；服务令牌按请求头确定组织。同时检查链路 ID 取自 traceparent。
     */
    @Test
    void basiraHeadersAreHonouredOnlyForServiceTokens() throws Exception {
        var filter = new BasiraAuthenticationFilter(verifier, factory(Set.of(), 3), List.of(), new ObjectMapper());
        AtomicReference<com.basira.sdk.context.BasiraContext> seen = new AtomicReference<>();
        var capture = new jakarta.servlet.http.HttpServlet() {
            @Override
            protected void service(jakarta.servlet.http.HttpServletRequest r, jakarta.servlet.http.HttpServletResponse s) {
                seen.set(ContextHolder.require());
            }
        };

        var user = new MockHttpServletRequest("GET", "/reports");
        user.addHeader("Authorization", "Bearer " + new TokenSigner(key).sign(userClaims("SES-1", 3)));
        user.addHeader(BasiraAuthenticationFilter.SERVICE_ORG_HEADER, "ORG-OTHER");
        user.addHeader("traceparent", "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01");
        var userResp = new MockHttpServletResponse();
        filter.doFilter(user, userResp, new MockFilterChain(capture));
        assertThat(seen.get().orgId()).isEqualTo("ORG-A");
        assertThat(seen.get().isService()).isFalse();
        assertThat(seen.get().traceId()).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");
        assertThat(userResp.getHeader(BasiraAuthenticationFilter.TRACE_HEADER)).isEqualTo("4bf92f3577b34da6a3ce929d0e0e4736");

        Map<String, Object> svc = new HashMap<>();
        svc.put("iss", "basira-iam");
        svc.put("sub", "svc:basira-biz");
        svc.put("acct_type", "SERVICE");
        svc.put("svc_perms", List.of("data.graph:write"));
        svc.put("org_id", "PLATFORM");
        svc.put("iat", new java.util.Date());
        svc.put("exp", new java.util.Date(System.currentTimeMillis() + 600_000));
        var service = new MockHttpServletRequest("GET", "/reports");
        service.addHeader("Authorization", "Bearer " + new TokenSigner(key).sign(svc));
        service.addHeader(BasiraAuthenticationFilter.SERVICE_ORG_HEADER, "ORG-OTHER");
        service.addHeader("traceparent", "garbage");
        service.addHeader(BasiraAuthenticationFilter.TRACE_HEADER, "trace-from-caller");
        filter.doFilter(service, new MockHttpServletResponse(), new MockFilterChain(capture));
        assertThat(seen.get().isService()).isTrue();
        assertThat(seen.get().orgId()).isEqualTo("ORG-OTHER");
        assertThat(seen.get().traceId()).isEqualTo("trace-from-caller");
    }

    @Test
    void logMaskerHidesSecrets() {
        String masked = com.basira.sdk.core.log.LogMasker.mask(
                "login password=Secret-1 token: abc.def {\"refresh_token\":\"r1\",\"name\":\"x\"} "
                        + "Authorization: Bearer eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJBQ0MifQ.sig "
                        + "https://minio/x?X-Amz-Signature=abcd&x=1 otp=123456 user=U001");
        assertThat(masked).doesNotContain("Secret-1", "abc.def", "r1", "eyJ", "abcd", "123456")
                .contains("user=U001", "\"name\":\"x\"", "x=1");
    }
}
