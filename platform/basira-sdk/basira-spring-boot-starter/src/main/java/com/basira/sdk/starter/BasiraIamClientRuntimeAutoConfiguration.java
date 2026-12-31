package com.basira.sdk.starter;

import com.basira.sdk.iamclient.IamEventHandler;
import com.basira.sdk.iamclient.PermissionSnapshotRefresher;
import com.basira.sdk.iamclient.RemoteAuthzVersionChecker;
import com.basira.sdk.security.SnapshotPermissionResolver;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;

/**
 * 远程授权数据的运行部分：权限快照定时拉取、就绪检查、订阅 {@code iam.events} 清除缓存。
 * 与 {@link BasiraIamClientAutoConfiguration} 分开，保证判断“某个 Bean 是否存在”时它已经注册。
 */
@AutoConfiguration(after = BasiraIamClientAutoConfiguration.class,
        afterName = "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration")
@ConditionalOnProperty(prefix = "basira.iam", name = "base-uri")
public class BasiraIamClientRuntimeAutoConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnBean(SnapshotPermissionResolver.class)
    PermissionSnapshotRefresher permissionSnapshotRefresher(SnapshotPermissionResolver resolver,
                                                            BasiraProperties props) {
        PermissionSnapshotRefresher r = new PermissionSnapshotRefresher(resolver,
                props.getIam().getSnapshotRefreshInterval());
        r.start();
        return r;
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(HealthIndicator.class)
    static class SnapshotHealth {
        /** 权限快照未加载时报告 DOWN，配合就绪探针，避免在所有请求都会被拒绝的状态下接收流量。 */
        @Bean
        HealthIndicator permissionSnapshotHealthIndicator(ObjectProvider<PermissionSnapshotRefresher> refresher) {
            return () -> {
                PermissionSnapshotRefresher r = refresher.getIfAvailable();
                return r == null || r.isLoaded() ? Health.up().build()
                        : Health.down().withDetail("reason", "permission snapshot not loaded").build();
            };
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(ConsumerFactory.class)
    @ConditionalOnBean(ConsumerFactory.class)
    static class IamEvents {
        /**
         * 每个实例用独立的消费组订阅 {@code iam.events}，从最新位置开始，收到全部事件（广播）。
         * 实例启动前发生的变化由定时拉取和缓存过期兜底。容器是生命周期 Bean，随应用启动和停止。
         */
        @Bean
        KafkaMessageListenerContainer<String, String> iamEventsListener(
                ConsumerFactory<?, ?> base, ObjectProvider<RemoteAuthzVersionChecker> authz,
                ObjectProvider<PermissionSnapshotRefresher> snapshots, BasiraProperties props) {
            Map<String, Object> config = new HashMap<>(base.getConfigurationProperties());
            config.put(ConsumerConfig.GROUP_ID_CONFIG, props.requireServiceName() + "-iam-cache-" + UUID.randomUUID());
            config.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "latest");
            config.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, true);
            var factory = new DefaultKafkaConsumerFactory<>(config, new StringDeserializer(), new StringDeserializer());
            ContainerProperties cp = new ContainerProperties(IamEventHandler.TOPIC);
            // 授权失败（如 Kafka 账号权限调整的瞬间）后每 10 秒重试，而不是停止监听（评审 Z18 实施中发现，2026-12-27）
            cp.setAuthExceptionRetryInterval(java.time.Duration.ofSeconds(10));
            IamEventHandler handler = new IamEventHandler(authz.getIfAvailable(), snapshots.getIfAvailable());
            cp.setMessageListener((MessageListener<String, String>) rec -> handler.handle(rec.value()));
            return new KafkaMessageListenerContainer<>(factory, cp);
        }
    }
}
