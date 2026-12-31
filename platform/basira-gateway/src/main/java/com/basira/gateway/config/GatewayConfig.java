package com.basira.gateway.config;

import com.basira.gateway.audit.GatewayAudit;
import com.basira.gateway.audit.ProbeCounter;
import com.basira.gateway.ratelimit.GatewayStore;
import com.basira.gateway.ratelimit.MemoryGatewayStore;
import com.basira.gateway.ratelimit.RedisGatewayStore;
import com.basira.gateway.route.RouteCatalog;
import com.basira.sdk.core.crypto.RemoteJwksSource;
import com.basira.sdk.core.crypto.TokenVerifier;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.timelimiter.TimeLimiterConfig;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.circuitbreaker.resilience4j.ReactiveResilience4JCircuitBreakerFactory;
import org.springframework.cloud.circuitbreaker.resilience4j.Resilience4JConfigBuilder;
import org.springframework.cloud.client.circuitbreaker.Customizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.kafka.core.KafkaTemplate;

@Configuration(proxyBeanMethods = false)
public class GatewayConfig {

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    RouteCatalog routeCatalog(GatewayProperties props) {
        return new RouteCatalog(props.getServices());
    }

    @Bean
    TokenVerifier tokenVerifier(GatewayProperties props, Clock clock) {
        if (props.getJwksUri() == null) {
            throw new IllegalStateException("basira.gateway.jwks-uri is required");
        }
        return new TokenVerifier(new RemoteJwksSource(URI.create(props.getJwksUri()), Duration.ofMinutes(10), clock),
                props.getIssuer(), clock);
    }

    @Bean
    GatewayStore gatewayStore(GatewayProperties props, ObjectProvider<ReactiveStringRedisTemplate> redis, Clock clock) {
        return switch (props.getStore()) {
            case "redis" -> new RedisGatewayStore(redis.getObject());
            case "memory" -> {
                LoggerFactory.getLogger(GatewayConfig.class)
                        .warn("Gateway uses the in-memory store: rate limits and session revocation are not shared");
                yield new MemoryGatewayStore(clock);
            }
            default -> throw new IllegalStateException("Unknown basira.gateway.store: " + props.getStore());
        };
    }

    @Bean
    GatewayAudit.Sender auditSender(GatewayProperties props, ObjectProvider<KafkaTemplate<String, String>> kafka) {
        return switch (props.getAudit()) {
            case "kafka" -> {
                KafkaTemplate<String, String> template = kafka.getObject();
                yield (key, payload, onFailure) -> template.send(GatewayAudit.TOPIC, key, payload)
                        .whenComplete((r, e) -> {
                            if (e != null) {
                                onFailure.accept(e);
                            }
                        });
            }
            case "log" -> (key, payload, onFailure) -> LoggerFactory.getLogger("basira.gateway.audit").warn("AUDIT {}", payload);
            case "memory" -> new RecordingAuditSender();
            default -> throw new IllegalStateException("Unknown basira.gateway.audit: " + props.getAudit());
        };
    }

    @Bean
    GatewayAudit gatewayAudit(Clock clock, GatewayAudit.Sender sender) {
        String instance = System.getenv().getOrDefault("HOSTNAME", "gateway");
        return new GatewayAudit(clock, instance, sender).signingKey(System.getenv("AUDIT_SIGNING_KEY"));
    }

    @Bean
    ProbeCounter probeCounter(Clock clock) {
        return new ProbeCounter(clock, 20);
    }

    /**
     * 熔断：最近 50 次中失败率超过 50%，或慢调用比例超过 80% 时打开，30 秒后半开（《API网关详细设计》3.3）。
     * 超时由 HTTP 客户端的响应超时控制（每条路由不同），这里的时间限制只作兜底，设得比最长的 SSE 还长。
     */
    @Bean
    Customizer<ReactiveResilience4JCircuitBreakerFactory> circuitBreakerDefaults(GatewayProperties props) {
        return factory -> factory.configureDefault(id -> new Resilience4JConfigBuilder(id)
                .circuitBreakerConfig(CircuitBreakerConfig.custom()
                        .slidingWindowSize(50)
                        .minimumNumberOfCalls(20)
                        .failureRateThreshold(50)
                        .slowCallRateThreshold(80)
                        .slowCallDurationThreshold(props.getDefaultTimeout().multipliedBy(8).dividedBy(10))
                        .waitDurationInOpenState(Duration.ofSeconds(30))
                        .build())
                .timeLimiterConfig(TimeLimiterConfig.custom().timeoutDuration(Duration.ofMinutes(5)).build())
                .build());
    }
}
