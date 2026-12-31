package com.basira.sdk.starter;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.sdk.iamclient.PermissionRegistrar;
import com.basira.sdk.iamclient.PermissionSnapshotRefresher;
import com.basira.sdk.iamclient.RemoteAuthzVersionChecker;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.basira.sdk.security.AuthzVersionChecker;
import com.basira.sdk.security.PermissionDeclarations;
import com.basira.sdk.security.PermissionResolver;
import com.basira.sdk.security.SnapshotPermissionResolver;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class IamClientAutoConfigurationTest {

    @Configuration(proxyBeanMethods = false)
    static class Base {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        PermissionDeclarations permissionDeclarations() {
            return PermissionDeclarations.loadFromClasspath(getClass().getClassLoader());
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class LocalAuthz {
        @Bean
        AuthzVersionChecker localChecker() {
            return id -> 1;
        }

        @Bean
        PermissionResolver localResolver() {
            return roles -> java.util.Set.of();
        }
    }

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(Base.class)
            .withConfiguration(AutoConfigurations.of(BasiraIamClientAutoConfiguration.class,
                    BasiraIamClientRuntimeAutoConfiguration.class))
            .withPropertyValues("basira.service-name=basira-biz");

    @Test
    void remoteImplementationsAreCreatedWhenBaseUriIsSet() {
        // 端口 1 上没有服务：快照拉取失败，就绪检查为 DOWN（不放行请求）
        runner.withPropertyValues("basira.iam.base-uri=http://127.0.0.1:1", "basira.iam.client-secret=s")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(ServiceTokenProvider.class);
                    assertThat(ctx).hasSingleBean(RemoteAuthzVersionChecker.class);
                    assertThat(ctx).hasSingleBean(SnapshotPermissionResolver.class);
                    assertThat(ctx).hasSingleBean(PermissionSnapshotRefresher.class);
                    assertThat(ctx).hasSingleBean(PermissionRegistrar.class);
                    HealthIndicator health = ctx.getBean("permissionSnapshotHealthIndicator", HealthIndicator.class);
                    assertThat(health.health().getStatus()).isEqualTo(Status.DOWN);
                });
    }

    @Test
    void missingClientSecretFailsStartup() {
        runner.withPropertyValues("basira.iam.base-uri=http://127.0.0.1:1")
                .run(ctx -> assertThat(ctx).hasFailed());
    }

    @Test
    void nothingIsCreatedWithoutBaseUri() {
        runner.run(ctx -> {
            assertThat(ctx).doesNotHaveBean(ServiceTokenProvider.class);
            assertThat(ctx).doesNotHaveBean(PermissionSnapshotRefresher.class);
        });
    }

    @Test
    void localImplementationsWin() {
        runner.withUserConfiguration(LocalAuthz.class)
                .withPropertyValues("basira.iam.base-uri=http://127.0.0.1:1", "basira.iam.client-secret=s")
                .run(ctx -> {
                    assertThat(ctx).doesNotHaveBean(RemoteAuthzVersionChecker.class);
                    assertThat(ctx).doesNotHaveBean(SnapshotPermissionResolver.class);
                    assertThat(ctx).doesNotHaveBean(PermissionSnapshotRefresher.class);
                    assertThat(ctx).hasSingleBean(ServiceTokenProvider.class); // 服务令牌仍可用于服务间调用
                });
    }
}
