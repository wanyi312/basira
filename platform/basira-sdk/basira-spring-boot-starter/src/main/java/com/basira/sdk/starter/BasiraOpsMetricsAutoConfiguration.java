package com.basira.sdk.starter;

import com.basira.sdk.event.DeadLetterStore;
import com.basira.sdk.event.OutboxRelay;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.Map;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;

/**
 * 运维指标（评审 Z58，阶段 0 第 0-3 项），经 {@code /actuator/prometheus} 暴露：
 * <ul>
 *   <li>{@code basira_outbox_pending}、{@code basira_outbox_failed}：未发送的事件条数；</li>
 *   <li>{@code basira_outbox_oldest_pending_seconds}：最早一条未发送事件的等待秒数（Kafka 不可用时持续增长）；</li>
 *   <li>{@code basira_dead_letters_new}：待处理的死信条数（有死信表的服务）。</li>
 * </ul>
 * 每次抓取最多查一次数据库（结果缓存 20 秒）；查询失败时值为 -1，不影响抓取其余指标。
 */
@AutoConfiguration(after = {BasiraEventAutoConfiguration.class, BasiraDeadLetterAutoConfiguration.class})
@ConditionalOnClass(MeterBinder.class)
public class BasiraOpsMetricsAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(BasiraOpsMetricsAutoConfiguration.class);

    @Bean
    MeterBinder basiraOpsMetrics(ObjectProvider<BasiraEventAutoConfiguration.OutboxRelayRunner> relay,
                                 ObjectProvider<DeadLetterStore> deadLetters) {
        return registry -> {
            BasiraEventAutoConfiguration.OutboxRelayRunner r = relay.getIfAvailable();
            if (r != null) {
                Cached<Map<String, Long>> stats = new Cached<>(() -> r.relay().stats());
                gauge(registry, "basira_outbox_pending", "未发送（等待重试）的 outbox 事件", () -> stats.get().get("PENDING"));
                gauge(registry, "basira_outbox_failed", "无法发送、需要人工处理的 outbox 事件", () -> stats.get().get("FAILED"));
                gauge(registry, "basira_outbox_oldest_pending_seconds", "最早一条未发送事件的等待秒数",
                        () -> stats.get().get("oldest_pending_seconds"));
            }
            DeadLetterStore d = deadLetters.getIfAvailable();
            if (d != null) {
                Cached<Map<String, Integer>> counts = new Cached<>(d::counts);
                gauge(registry, "basira_dead_letters_new", "待处理的死信", () -> counts.get().get("NEW"));
            }
        };
    }

    private static void gauge(MeterRegistry registry, String name, String help, Supplier<? extends Number> value) {
        Gauge.builder(name, () -> {
            try {
                Number n = value.get();
                return n == null ? 0 : n.doubleValue();
            } catch (RuntimeException e) {
                log.debug("Metric {} unavailable", name, e);
                return -1;
            }
        }).description(help).register(registry);
    }

    /** 20 秒内复用上一次的查询结果。 */
    static final class Cached<T> {
        private final Supplier<T> loader;
        private T value;
        private long at;

        Cached(Supplier<T> loader) {
            this.loader = loader;
        }

        synchronized T get() {
            long now = System.currentTimeMillis();
            if (value == null || now - at > 20_000) {
                value = loader.get();
                at = now;
            }
            return value;
        }
    }
}
