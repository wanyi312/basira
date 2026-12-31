package com.basira.sdk.starter;

import com.basira.sdk.core.crypto.JwksSource;
import com.basira.sdk.core.crypto.RemoteJwksSource;
import com.basira.sdk.core.crypto.TokenVerifier;
import com.basira.sdk.security.AccessDeniedListener;
import com.basira.sdk.security.AuthzVersionChecker;
import com.basira.sdk.security.BasiraAuthenticationFilter;
import com.basira.sdk.security.ContextFactory;
import com.basira.sdk.security.PermissionAspect;
import com.basira.sdk.security.PermissionDeclarationVerifier;
import com.basira.sdk.security.PermissionDeclarations;
import com.basira.sdk.security.PermissionResolver;
import com.basira.sdk.security.SessionRevocationChecker;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Clock;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 令牌校验与权限。{@link SessionRevocationChecker}、{@link AuthzVersionChecker}、{@link PermissionResolver}
 * 必须存在：缺少时应用启动失败，而不是默认放行。账号权限服务以本地实现提供它们，其他服务使用远程实现。
 *
 * <p>必须排在 Redis 自动配置之后：否则下面的 {@code @ConditionalOnBean(StringRedisTemplate)} 判断时 Redis 的 Bean 还没有注册，
 * 真实启动时没有 {@link SessionRevocationChecker}、启动失败（测试中各服务自己提供，所以没有发现；2026-12-16 在验证服务器上发现）。
 */
@AutoConfiguration(afterName = "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration")
@EnableConfigurationProperties(BasiraProperties.class)
public class BasiraSecurityAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    Clock basiraClock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConditionalOnMissingBean
    JwksSource jwksSource(BasiraProperties props) {
        String uri = props.getIam().getJwksUri();
        if (uri == null && props.getIam().getBaseUri() != null) {
            uri = props.getIam().getBaseUri().replaceAll("/+$", "") + "/.well-known/jwks.json";
        }
        if (uri == null) {
            throw new IllegalStateException("basira.iam.jwks-uri or basira.iam.base-uri must be configured "
                    + "(or provide a JwksSource bean)");
        }
        return new RemoteJwksSource(URI.create(uri));
    }

    @Bean
    @ConditionalOnMissingBean
    TokenVerifier tokenVerifier(JwksSource jwks, BasiraProperties props, Clock clock) {
        return new TokenVerifier(jwks, props.getIam().getIssuer(), clock);
    }

    @Bean
    @ConditionalOnMissingBean(SessionRevocationChecker.class)
    @ConditionalOnClass(StringRedisTemplate.class)
    @ConditionalOnBean(StringRedisTemplate.class)
    SessionRevocationChecker redisSessionRevocationChecker(StringRedisTemplate redis) {
        return sid -> Boolean.TRUE.equals(redis.hasKey("iam:revoked-sid:" + sid));
    }

    @Bean
    ContextFactory basiraContextFactory(SessionRevocationChecker revocation, AuthzVersionChecker authz,
                                        PermissionResolver permissions) {
        return new ContextFactory(revocation, authz, permissions);
    }

    @Bean
    FilterRegistrationBean<BasiraAuthenticationFilter> basiraAuthenticationFilter(
            TokenVerifier verifier, ContextFactory factory, BasiraProperties props, ObjectMapper json) {
        var reg = new FilterRegistrationBean<>(
                new BasiraAuthenticationFilter(verifier, factory, props.getSecurity().getPublicPaths(), json));
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        return reg;
    }

    @Bean
    PermissionDeclarations permissionDeclarations(ApplicationContext ctx) {
        return PermissionDeclarations.loadFromClasspath(ctx.getClassLoader());
    }

    @Bean
    static PermissionDeclarationVerifier permissionDeclarationVerifier(ApplicationContext ctx,
                                                                       ObjectProvider<PermissionDeclarations> decl) {
        return new PermissionDeclarationVerifier(ctx, PermissionDeclarations.loadFromClasspath(ctx.getClassLoader()));
    }

    @Bean
    PermissionAspect permissionAspect(List<AccessDeniedListener> listeners) {
        return new PermissionAspect(listeners);
    }
}
