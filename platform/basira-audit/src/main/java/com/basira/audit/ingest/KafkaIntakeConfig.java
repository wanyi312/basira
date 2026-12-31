package com.basira.audit.ingest;

import java.nio.charset.StandardCharsets;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * 订阅 {@code audit.events}（消费组 basira-audit）。分区号即哈希链号：一个分区同一时刻只由一个消费者处理，
 * 写入时再以链末端行加锁兜底。写入失败（如数据库不可用）无限重试、不进死信——审计事件不能丢；
 * 结构不合格的事件由写入器存入 {@code au_malformed}，不会阻塞。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "audit", name = "kafka-enabled", havingValue = "true", matchIfMissing = true)
public class KafkaIntakeConfig {

    @Bean
    ConcurrentMessageListenerContainer<String, String> auditEventContainer(ConsumerFactory<String, String> factory,
                                                                         AuditWriter writer) {
        ContainerProperties cp = new ContainerProperties("audit.events");
        // 授权失败（如 Kafka 账号权限调整的瞬间）后每 10 秒重试，而不是停止监听（评审 Z18 实施中发现，2026-12-27）
        cp.setAuthExceptionRetryInterval(java.time.Duration.ofSeconds(10));
        cp.setAckMode(ContainerProperties.AckMode.RECORD);
        cp.setMessageListener((MessageListener<String, String>) r ->
                writer.write(r.partition(), r.value() == null ? new byte[0] : r.value().getBytes(StandardCharsets.UTF_8)));
        var container = new ConcurrentMessageListenerContainer<>(factory, cp);
        container.setConcurrency(3);
        ExponentialBackOff backOff = new ExponentialBackOff(1000, 2);
        backOff.setMaxInterval(30_000);
        container.setCommonErrorHandler(new DefaultErrorHandler(backOff));
        return container;
    }
}
