package com.basira.sdk.event;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 收集本服务的死信：订阅 {@code <主题>-dlt}（Spring Kafka 的 DeadLetterPublishingRecoverer 写入的死信主题），
 * 只保留原消费组属于本服务的消息，写入 {@link DeadLetterStore}。死信主题由订阅同一主题的各服务共用，所以必须按消费组过滤。
 * 写库失败时每 5 秒重试，不跳过（死信不能再丢）。
 */
public final class DeadLetterCollector {

    private static final Logger log = LoggerFactory.getLogger(DeadLetterCollector.class);
    public static final String DLT_SUFFIX = "-dlt";

    private DeadLetterCollector() {
    }

    /**
     * @param ownGroups 本服务的消费组（例如 basira-biz、basira-biz-track）
     * @param topics    本服务订阅的原主题
     */
    public static ConcurrentMessageListenerContainer<String, String> container(ConsumerFactory<String, String> factory,
                                                                              DeadLetterStore store, Set<String> ownGroups,
                                                                              String... topics) {
        String[] dlts = Arrays.stream(topics).map(t -> t + DLT_SUFFIX).toArray(String[]::new);
        ContainerProperties cp = new ContainerProperties(dlts);
        // 授权失败（如 Kafka 账号权限调整的瞬间）后每 10 秒重试，而不是停止监听（评审 Z18 实施中发现，2026-12-27）
        cp.setAuthExceptionRetryInterval(java.time.Duration.ofSeconds(10));
        cp.setGroupId(ownGroups.stream().sorted().findFirst().orElseThrow() + "-dlt-collector");
        cp.setAckMode(ContainerProperties.AckMode.RECORD);
        Properties p = new Properties();
        p.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");   // 首次启动时收集保留期内已有的死信
        cp.setKafkaConsumerProperties(p);
        cp.setMessageListener((MessageListener<String, String>) r -> {
            DeadLetterStore.Incoming in = parse(r, ownGroups);
            if (in != null && store.record(in)) {
                log.warn("Dead letter recorded: topic={} group={} exception={}", in.originalTopic(), in.consumerGroup(), in.exceptionClass());
            }
        });
        var container = new ConcurrentMessageListenerContainer<>(factory, cp);
        container.setConcurrency(1);
        container.setCommonErrorHandler(new DefaultErrorHandler(new FixedBackOff(5_000, FixedBackOff.UNLIMITED_ATTEMPTS)));
        return container;
    }

    /** 解析死信主题中的一条消息；不是本服务消费组的返回 null。 */
    public static DeadLetterStore.Incoming parse(ConsumerRecord<String, String> r, Set<String> ownGroups) {
        String group = text(r, KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP);
        if (group == null || !ownGroups.contains(group)) {
            return null;
        }
        String originalTopic = text(r, KafkaHeaders.DLT_ORIGINAL_TOPIC);
        if (originalTopic == null) {
            originalTopic = r.topic().endsWith(DLT_SUFFIX) ? r.topic().substring(0, r.topic().length() - DLT_SUFFIX.length()) : r.topic();
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (Header h : r.headers()) {
            if (h.value() != null && !h.key().startsWith("kafka_")) {
                headers.put(h.key(), new String(h.value(), StandardCharsets.UTF_8));
            }
        }
        String cause = text(r, KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN);
        String fqcn = text(r, KafkaHeaders.DLT_EXCEPTION_FQCN);
        return new DeadLetterStore.Incoming(r.topic(), r.partition(), r.offset(), originalTopic,
                intHeader(r, KafkaHeaders.DLT_ORIGINAL_PARTITION), longHeader(r, KafkaHeaders.DLT_ORIGINAL_OFFSET), group, r.key(),
                headers, r.value(), cause != null ? cause : fqcn, text(r, KafkaHeaders.DLT_EXCEPTION_MESSAGE),
                text(r, KafkaHeaders.DLT_EXCEPTION_STACKTRACE),
                r.timestamp() > 0 ? Instant.ofEpochMilli(r.timestamp()) : Instant.now());
    }

    private static Header last(ConsumerRecord<String, String> r, String key) {
        return r.headers().lastHeader(key);
    }

    private static String text(ConsumerRecord<String, String> r, String key) {
        Header h = last(r, key);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    private static Integer intHeader(ConsumerRecord<String, String> r, String key) {
        Header h = last(r, key);
        return h != null && h.value() != null && h.value().length == 4 ? ByteBuffer.wrap(h.value()).getInt() : null;
    }

    private static Long longHeader(ConsumerRecord<String, String> r, String key) {
        Header h = last(r, key);
        return h != null && h.value() != null && h.value().length == 8 ? ByteBuffer.wrap(h.value()).getLong() : null;
    }
}
