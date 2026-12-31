package com.basira.data.event;

import com.basira.data.config.DataProperties;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.util.backoff.ExponentialBackOff;

/**
 * 订阅 source.track.batch、biz.events、iam.events、task.events（消费组 basira-data，多个实例分摊分区）。处理失败按 1、2、4…秒重试，
 * 约 1 分钟后转入 {@code <主题>-dlt} 死信主题，由下面的收集器写入 sdk_dead_letter，在管理台查看、重放、丢弃。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "data", name = "kafka-enabled", havingValue = "true", matchIfMissing = true)
public class KafkaIntakeConfig {

    @Bean
    ConcurrentMessageListenerContainer<String, String> dataEventContainer(ConsumerFactory<String, String> factory,
                                                                         KafkaTemplate<?, ?> template,
                                                                         DataProperties props, EventIntake intake) {
        ContainerProperties cp = new ContainerProperties("source.track.batch", "biz.events", "iam.events", "task.events");
        // 授权失败（如 Kafka 账号权限调整的瞬间）后每 10 秒重试，而不是停止监听（评审 Z18 实施中发现，2026-12-27）
        cp.setAuthExceptionRetryInterval(java.time.Duration.ofSeconds(10));
        cp.setAckMode(ContainerProperties.AckMode.RECORD);
        cp.setMessageListener((MessageListener<String, String>) r -> intake.handle(headers(r), r.value()));
        var container = new ConcurrentMessageListenerContainer<>(factory, cp);
        container.setConcurrency(3);
        ExponentialBackOff backOff = new ExponentialBackOff(1000, 2);
        backOff.setMaxInterval(30_000);
        backOff.setMaxElapsedTime(60_000);
        DefaultErrorHandler handler = new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template), backOff);
        // 数据格式错误重试也不会成功，直接进死信
        handler.addNotRetryableExceptions(IllegalArgumentException.class);
        container.setCommonErrorHandler(handler);
        return container;
    }

    /** 收集本服务的死信（订阅各主题的 -dlt，只保留本服务消费组的），供管理台查看、重放、丢弃。 */
    @Bean
    ConcurrentMessageListenerContainer<String, String> dataDeadLetterCollector(ConsumerFactory<String, String> factory,
            com.basira.sdk.event.DeadLetterStore store, 
            @org.springframework.beans.factory.annotation.Value("${spring.kafka.consumer.group-id}") String group) {
        return com.basira.sdk.event.DeadLetterCollector.container(factory, store, java.util.Set.of(group), "source.track.batch", "biz.events", "iam.events", "task.events");
    }

    static Map<String, String> headers(ConsumerRecord<String, String> r) {
        Map<String, String> h = new HashMap<>();
        for (Header header : r.headers()) {
            if (header.value() != null) {
                h.put(header.key(), new String(header.value(), StandardCharsets.UTF_8));
            }
        }
        return h;
    }
}
