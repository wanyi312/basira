package com.basira.sdk.starter;

import com.basira.sdk.web.GlobalExceptionHandler;
import com.basira.sdk.web.IdempotencyFilter;
import com.basira.sdk.web.IdempotencyStore;
import com.basira.sdk.web.InMemoryIdempotencyStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.Optional;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.StringRedisTemplate;

@AutoConfiguration(after = BasiraSecurityAutoConfiguration.class,
        afterName = "org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration")
public class BasiraWebAutoConfiguration {

    /** 全平台 JSON 字段统一使用 snake_case（与事件、审计、文档示例一致）。 */
    @Bean
    org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer basiraJsonNaming() {
        return b -> b.propertyNamingStrategy(com.fasterxml.jackson.databind.PropertyNamingStrategies.SNAKE_CASE);
    }

    @Bean
    GlobalExceptionHandler basiraGlobalExceptionHandler() {
        return new GlobalExceptionHandler();
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(StringRedisTemplate.class)
    IdempotencyStore redisIdempotencyStore(StringRedisTemplate redis) {
        return new RedisIdempotencyStore(redis);
    }

    @Bean
    @ConditionalOnMissingBean
    IdempotencyStore inMemoryIdempotencyStore() {
        LoggerFactory.getLogger(BasiraWebAutoConfiguration.class)
                .warn("No Redis configured: idempotency keys are kept in memory (single instance only)");
        return new InMemoryIdempotencyStore();
    }

    @Bean
    FilterRegistrationBean<IdempotencyFilter> basiraIdempotencyFilter(IdempotencyStore store, BasiraProperties props,
                                                                      ObjectMapper json) {
        var reg = new FilterRegistrationBean<>(
                new IdempotencyFilter(store, props.getSecurity().getIdempotencyExemptPaths(), json));
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 20); // 在认证过滤器之后
        return reg;
    }

    @Bean
    FilterRegistrationBean<com.basira.sdk.web.OperationReasonFilter> basiraOperationReasonFilter() {
        var reg = new FilterRegistrationBean<>(new com.basira.sdk.web.OperationReasonFilter());
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        return reg;
    }

    static final class RedisIdempotencyStore implements IdempotencyStore {
        private final StringRedisTemplate redis;
        private final ObjectMapper json = new ObjectMapper();

        RedisIdempotencyStore(StringRedisTemplate redis) {
            this.redis = redis;
        }

        @Override
        public boolean tryStart(String key, Duration ttl) {
            return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, "", ttl));
        }

        @Override
        public Optional<StoredResponse> completed(String key) {
            String v = redis.opsForValue().get(key);
            if (v == null || v.isEmpty()) {
                return Optional.empty();
            }
            try {
                return Optional.of(json.readValue(v, StoredResponse.class));
            } catch (Exception e) {
                return Optional.empty();
            }
        }

        @Override
        public void complete(String key, StoredResponse response, Duration ttl) {
            try {
                redis.opsForValue().set(key, json.writeValueAsString(response), ttl);
            } catch (Exception e) {
                redis.delete(key);
            }
        }

        @Override
        public void release(String key) {
            redis.delete(key);
        }
    }
}
