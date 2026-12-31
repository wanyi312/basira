package com.basira.sdk.starter;

import com.basira.sdk.event.DeadLetterReplayer;
import com.basira.sdk.event.DeadLetterStore;
import com.basira.sdk.security.AccessDeniedListener;
import com.basira.sdk.security.PermissionDeclaration;
import com.basira.sdk.security.PermissionDeclarations;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 死信（2026-12-17）：服务提供 {@link DeadLetterReplayer} 后启用。服务库中须有 {@code sdk_dead_letter} 表，
 * permissions.yml 中须声明 {@code <域>.dead-letter:manage}（没有声明时启动失败，避免接口无人能用）。
 * 死信的收集（订阅 {@code <主题>-dlt}）由服务用 {@code DeadLetterCollector.container(...)} 声明，因为只有服务知道自己订阅了哪些主题。
 */
@AutoConfiguration(after = {BasiraEventAutoConfiguration.class, BasiraSecurityAutoConfiguration.class})
@ConditionalOnBean({DeadLetterReplayer.class, JdbcTemplate.class})
public class BasiraDeadLetterAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    DeadLetterStore deadLetterStore(JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        return new DeadLetterStore(jdbc, json, clock);
    }

    @Bean
    DeadLetterController deadLetterController(DeadLetterStore store, DeadLetterReplayer replayer,
                                              PermissionDeclarations declarations, ObjectProvider<AccessDeniedListener> listeners,
                                              ObjectProvider<BasiraEventAutoConfiguration.OutboxRelayRunner> relay) {
        var r = relay.getIfAvailable();
        return new DeadLetterController(store, replayer, permissionCode(declarations), listeners.orderedStream().toList(),
                r == null ? null : r.relay());
    }

    @Bean
    DeadLetterMaintenance deadLetterMaintenance(DeadLetterStore store) {
        return new DeadLetterMaintenance(store);
    }

    /** 本服务声明的 {@code <域>.dead-letter:manage}。 */
    static String permissionCode(PermissionDeclarations declarations) {
        List<String> codes = declarations.all().stream().map(PermissionDeclaration::code)
                .filter(c -> c.endsWith(".dead-letter:manage")).toList();
        if (codes.size() != 1) {
            throw new IllegalStateException("Exactly one <domain>.dead-letter:manage permission must be declared, found " + codes);
        }
        return codes.get(0);
    }

    /** 处理过的死信保留 30 天；重放中途进程退出留下的 REPLAYING 10 分钟后退回 NEW。 */
    static final class DeadLetterMaintenance implements DisposableBean {
        private static final Logger log = LoggerFactory.getLogger(DeadLetterMaintenance.class);
        private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> new Thread(r, "basira-dead-letter"));

        DeadLetterMaintenance(DeadLetterStore store) {
            exec.scheduleWithFixedDelay(() -> {
                try {
                    store.releaseStuck(Duration.ofMinutes(10));
                    store.purgeHandled(Duration.ofDays(30));
                } catch (RuntimeException e) {
                    log.warn("Dead letter maintenance failed", e);
                }
            }, 5, 10, TimeUnit.MINUTES);
        }

        @Override
        public void destroy() {
            exec.shutdownNow();
        }
    }
}
