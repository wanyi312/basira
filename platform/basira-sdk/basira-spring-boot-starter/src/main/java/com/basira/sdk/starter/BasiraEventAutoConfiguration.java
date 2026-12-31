package com.basira.sdk.starter;

import com.basira.sdk.audit.AuditAspect;
import com.basira.sdk.audit.AuditEvents;
import com.basira.sdk.audit.AuditSink;
import com.basira.sdk.audit.AuditingAccessDeniedListener;
import com.basira.sdk.audit.OutboxAuditSink;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.event.IdempotentConsumer;
import com.basira.sdk.event.OutboxRelay;
import com.basira.sdk.event.OutboxSender;
import com.basira.sdk.security.PermissionDeclarations;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.transaction.support.TransactionTemplate;

/** 事件 outbox、幂等消费、审计。需要 JdbcTemplate（服务库中必须有 sdk_outbox、sdk_consumed_event 两张表）。 */
// 必须排在 Kafka 自动配置之后：否则 KafkaSender 的 @ConditionalOnBean(KafkaTemplate) 不成立，outbox 没有发送者，事件不会发出
@AutoConfiguration(after = BasiraSecurityAutoConfiguration.class,
        afterName = {"org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration",
                "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration"})
@ConditionalOnBean(JdbcTemplate.class)
public class BasiraEventAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    EventPublisher eventPublisher(JdbcTemplate jdbc, ObjectMapper json, BasiraProperties props, Clock clock) {
        return new EventPublisher(jdbc, json, props.requireServiceName(), clock);
    }

    @Bean
    @ConditionalOnMissingBean
    IdempotentConsumer idempotentConsumer(JdbcTemplate jdbc, TransactionTemplate tx, BasiraProperties props,
                                          Clock clock) {
        // 服务自身的权限点（如 data.public:write）由服务令牌决定；消费消息时只授予显式配置的权限
        return new IdempotentConsumer(jdbc, tx, props.requireServiceName(), Set.of(), clock);
    }

    @Bean
    AuditEvents auditEvents(BasiraProperties props, Clock clock) {
        return new AuditEvents(props.requireServiceName(), clock);
    }

    @Bean
    @ConditionalOnMissingBean
    AuditSink auditSink(JdbcTemplate jdbc, TransactionTemplate tx, ObjectMapper json,
                        @org.springframework.beans.factory.annotation.Value("${AUDIT_SIGNING_KEY:}") String signingKey) {
        return new OutboxAuditSink(jdbc, tx, json).signingKey(signingKey);
    }

    @Bean
    AuditAspect auditAspect(AuditEvents events, AuditSink sink, PermissionDeclarations declarations,
                            TransactionTemplate tx) {
        return new AuditAspect(events, sink, declarations, tx);
    }

    @Bean
    AuditingAccessDeniedListener auditingAccessDeniedListener(AuditEvents events, AuditSink sink) {
        return new AuditingAccessDeniedListener(events, sink);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(KafkaTemplate.class)
    static class KafkaSender {
        @Bean
        @ConditionalOnMissingBean(OutboxSender.class)
        @ConditionalOnBean(KafkaTemplate.class)
        OutboxSender kafkaOutboxSender(KafkaTemplate<String, String> kafka) {
            return (topic, key, headers, payload) -> {
                var b = MessageBuilder.withPayload(payload).setHeader(KafkaHeaders.TOPIC, topic);
                if (key != null) {
                    b.setHeader(KafkaHeaders.KEY, key);
                }
                headers.forEach(b::setHeader);
                kafka.send(b.build()).get(10, TimeUnit.SECONDS); // 等待 broker 确认后才标记为已发送
            };
        }
    }

    /** outbox 投递线程。没有 {@link OutboxSender} 时不启动（例如单元测试）。 */
    @Bean
    @ConditionalOnBean(OutboxSender.class)
    @ConditionalOnProperty(prefix = "basira.outbox", name = "relay-enabled", matchIfMissing = true)
    OutboxRelayRunner outboxRelayRunner(JdbcTemplate jdbc, TransactionTemplate tx, OutboxSender sender,
                                        ObjectMapper json, Clock clock, BasiraProperties props) {
        var o = props.getOutbox();
        return new OutboxRelayRunner(new OutboxRelay(jdbc, tx, sender, json, clock, o.getBatchSize(), o.getMaxAttempts()),
                o.getRelayInterval().toMillis(), o.getRetention());
    }

    static final class OutboxRelayRunner implements DisposableBean {
        private static final Logger log = LoggerFactory.getLogger(OutboxRelayRunner.class);
        private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(
                r -> new Thread(r, "basira-outbox-relay"));

        private final OutboxRelay relay;

        /** 指标和运维接口使用。 */
        OutboxRelay relay() {
            return relay;
        }

        OutboxRelayRunner(OutboxRelay relay, long intervalMillis, java.time.Duration retention) {
            this.relay = relay;
            exec.scheduleWithFixedDelay(() -> {
                try {
                    while (relay.relayOnce() > 0) {
                        // 有积压时连续处理
                    }
                } catch (RuntimeException e) {
                    log.warn("Outbox relay round failed", e);
                }
            }, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
            exec.scheduleWithFixedDelay(() -> {
                try {
                    relay.purgeSent(retention);
                } catch (RuntimeException e) {
                    log.warn("Outbox purge failed", e);
                }
            }, 1, 60, TimeUnit.MINUTES);
        }

        @Override
        public void destroy() {
            exec.shutdownNow();
        }
    }
}
