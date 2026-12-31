package com.basira.sdk.starter;

import com.basira.sdk.iamclient.IamClient;
import com.basira.sdk.iamclient.PermissionRegistrar;
import com.basira.sdk.iamclient.PermissionSnapshotRefresher;
import com.basira.sdk.iamclient.RemoteAuthzVersionChecker;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.basira.sdk.security.AuthzVersionChecker;
import com.basira.sdk.security.PermissionDeclarations;
import com.basira.sdk.security.PermissionResolver;
import com.basira.sdk.security.SnapshotPermissionResolver;
import java.net.URI;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.event.EventListener;

/**
 * 除账号权限服务以外的服务，通过 HTTP 从账号权限服务获取授权数据（配置了 {@code basira.iam.base-uri} 时启用）：
 * <ul>
 *   <li>服务令牌：缓存并自动续期，其他组件通过 {@link ServiceTokenProvider} 获取；</li>
 *   <li>权限快照：定时拉取，收到变更事件时立即拉取；首次加载前服务报告为未就绪；</li>
 *   <li>授权版本：按账号缓存 60 秒，收到变更事件时清除；</li>
 *   <li>权限点注册：启动完成后在后台注册本服务的权限点，失败时重试。</li>
 * </ul>
 * 账号权限服务自身提供本地实现，这里的 Bean 都以 {@code @ConditionalOnMissingBean} 让位。
 */
@AutoConfiguration(before = BasiraSecurityAutoConfiguration.class)
@EnableConfigurationProperties(BasiraProperties.class)
@ConditionalOnProperty(prefix = "basira.iam", name = "base-uri")
public class BasiraIamClientAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    IamClient iamClient(BasiraProperties props) {
        return new IamClient(URI.create(props.getIam().getBaseUri()), props.getIam().getTimeout());
    }

    @Bean
    @ConditionalOnMissingBean
    ServiceTokenProvider serviceTokenProvider(IamClient client, BasiraProperties props, Clock clock) {
        BasiraProperties.Iam iam = props.getIam();
        String id = iam.getClientId() != null ? iam.getClientId() : props.requireServiceName();
        if (iam.getClientSecret() == null || iam.getClientSecret().isBlank()) {
            throw new IllegalStateException("basira.iam.client-secret must be configured when basira.iam.base-uri is set");
        }
        return ServiceTokenProvider.of(client, id, iam.getClientSecret(), clock);
    }

    @Bean
    @ConditionalOnMissingBean(AuthzVersionChecker.class)
    RemoteAuthzVersionChecker remoteAuthzVersionChecker(IamClient client, ServiceTokenProvider tokens,
                                                        BasiraProperties props, Clock clock) {
        return new RemoteAuthzVersionChecker(client, tokens, clock, props.getIam().getAuthzCacheTtl(),
                props.getIam().getAuthzStaleGrace());
    }

    @Bean
    @ConditionalOnMissingBean(PermissionResolver.class)
    SnapshotPermissionResolver snapshotPermissionResolver(IamClient client, ServiceTokenProvider tokens) {
        return new SnapshotPermissionResolver(since -> tokens.call(t -> client.permissionSnapshot(since, t)));
    }

    @Bean
    @ConditionalOnMissingBean
    PermissionRegistrar permissionRegistrar(IamClient client, ServiceTokenProvider tokens, BasiraProperties props,
                                            PermissionDeclarations declarations,
                                            ObjectProvider<PermissionSnapshotRefresher> refresher) {
        return new PermissionRegistrar(client, tokens, props.requireServiceName(), declarations.all(),
                () -> refresher.ifAvailable(PermissionSnapshotRefresher::refreshNow));
    }

    @Bean
    RegistrarStarter basiraPermissionRegistrarStarter(PermissionRegistrar registrar) {
        return new RegistrarStarter(registrar);
    }

    /** 启动完成后再注册，避免服务还没准备好就出现在权限目录里。 */
    static final class RegistrarStarter {
        private final PermissionRegistrar registrar;

        RegistrarStarter(PermissionRegistrar registrar) {
            this.registrar = registrar;
        }

        @EventListener(ApplicationReadyEvent.class)
        public void onReady() {
            registrar.startInBackground();
        }

        @jakarta.annotation.PreDestroy
        public void stop() {
            registrar.stop();
        }
    }
}
