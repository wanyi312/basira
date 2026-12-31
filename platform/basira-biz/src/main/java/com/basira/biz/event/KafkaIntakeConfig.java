package com.basira.biz.event;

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
 * 消费者（12 部署）：{@code biz.worker=true} 订阅 data.events、biz.events、iam.events（消费组 basira-biz）；
 * {@code biz.worker-track=true} 以独立的消费组 basira-biz-track 订阅 source.track.batch（消息键为 track_key，同一航迹顺序处理）。
 * 失败按 1、2、4…秒重试，约 2 分钟后进入死信主题。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "biz", name = "kafka-enabled", havingValue = "true", matchIfMissing = true)
public class KafkaIntakeConfig {

    @Bean
    @ConditionalOnProperty(prefix = "biz", name = "worker", havingValue = "true", matchIfMissing = true)
    ConcurrentMessageListenerContainer<String, String> bizEventContainer(ConsumerFactory<String, String> factory,
                                                                        KafkaTemplate<?, ?> template, EventIntake intake) {
        return container(factory, template, intake, "basira-biz", 3, "data.events", "biz.events", "iam.events");
    }

    @Bean
    @ConditionalOnProperty(prefix = "biz", name = "worker-track", havingValue = "true", matchIfMissing = true)
    ConcurrentMessageListenerContainer<String, String> bizTrackContainer(ConsumerFactory<String, String> factory,
                                                                        KafkaTemplate<?, ?> template, EventIntake intake) {
        return container(factory, template, intake, "basira-biz-track", 3, "source.track.batch");
    }

    private static ConcurrentMessageListenerContainer<String, String> container(ConsumerFactory<String, String> factory,
                                                                               KafkaTemplate<?, ?> template, EventIntake intake,
                                                                               String group, int concurrency, String... topics) {
        ContainerProperties cp = new ContainerProperties(topics);
        // 授权失败（如 Kafka 账号权限调整的瞬间）后每 10 秒重试，而不是停止监听（评审 Z18 实施中发现，2026-12-27）
        cp.setAuthExceptionRetryInterval(java.time.Duration.ofSeconds(10));
        cp.setGroupId(group);
        cp.setAckMode(ContainerProperties.AckMode.RECORD);
        cp.setMessageListener((MessageListener<String, String>) r -> intake.handle(headers(r), r.value()));
        var container = new ConcurrentMessageListenerContainer<>(factory, cp);
        container.setConcurrency(concurrency);
        ExponentialBackOff backOff = new ExponentialBackOff(1000, 2);
        backOff.setMaxInterval(30_000);
        backOff.setMaxElapsedTime(120_000);
        DefaultErrorHandler handler = new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template), backOff);
        handler.addNotRetryableExceptions(IllegalArgumentException.class);
        container.setCommonErrorHandler(handler);
        return container;
    }

    /** 收集本服务的死信（订阅各主题的 -dlt，只保留本服务消费组的），供管理台查看、重放、丢弃。 */
    @Bean
    ConcurrentMessageListenerContainer<String, String> bizDeadLetterCollector(ConsumerFactory<String, String> factory,
            com.basira.sdk.event.DeadLetterStore store, 
            @org.springframework.beans.factory.annotation.Value("${spring.kafka.consumer.group-id}") String group) {
        return com.basira.sdk.event.DeadLetterCollector.container(factory, store, java.util.Set.of(group, group + "-track"), "data.events", "biz.events", "iam.events", "source.track.batch");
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
