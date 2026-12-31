package com.basira.sdk.starter;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.sdk.event.OutboxSender;
import com.basira.sdk.security.AuthzVersionChecker;
import com.basira.sdk.security.PermissionResolver;
import com.basira.sdk.security.SessionRevocationChecker;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 自动配置的顺序（2026-12-16 在验证服务器上发现的问题）：SDK 的 Bean 依赖 Spring Boot 自动配置创建的 Redis、Kafka Bean，
 * 必须排在它们之后。这里故意把 SDK 的自动配置写在前面，靠注解中的顺序声明排好；顺序声明缺失时这两个测试失败。
 * 服务的端到端测试自己提供这些 Bean，覆盖不到这个问题。
 */
class AutoConfigurationOrderTest {

    @Configuration(proxyBeanMethods = false)
    static class Authz {
        @Bean
        AuthzVersionChecker authzVersionChecker() {
            return id -> 1;
        }

        @Bean
        PermissionResolver permissionResolver() {
            return roles -> Set.of();
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Jdbc {
        @Bean
        DataSource dataSource() {
            return new SimpleDriverDataSource();
        }

        @Bean
        JdbcTemplate jdbcTemplate(DataSource ds) {
            return new JdbcTemplate(ds);
        }

        @Bean
        TransactionTemplate transactionTemplate(DataSource ds) {
            return new TransactionTemplate(new DataSourceTransactionManager(ds));
        }

        @Bean
        ObjectMapper objectMapper() {
            return new ObjectMapper();
        }
    }

    @Test
    void redisRevocationCheckerIsCreatedFromBootRedisAutoConfiguration() {
        new WebApplicationContextRunner()
                .withUserConfiguration(Authz.class, Jdbc.class)
                .withConfiguration(AutoConfigurations.of(BasiraSecurityAutoConfiguration.class, RedisAutoConfiguration.class))
                .withPropertyValues("basira.service-name=basira-test", "basira.iam.jwks-uri=http://127.0.0.1:1/jwks.json")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(SessionRevocationChecker.class);
                });
    }

    @Test
    void outboxSenderIsCreatedFromBootKafkaAutoConfiguration() {
        new WebApplicationContextRunner()
                .withUserConfiguration(Authz.class, Jdbc.class)
                .withConfiguration(AutoConfigurations.of(BasiraEventAutoConfiguration.class, BasiraSecurityAutoConfiguration.class,
                        RedisAutoConfiguration.class, KafkaAutoConfiguration.class))
                .withPropertyValues("basira.service-name=basira-test", "basira.iam.jwks-uri=http://127.0.0.1:1/jwks.json",
                        "basira.outbox.relay-enabled=false")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    assertThat(ctx).hasSingleBean(OutboxSender.class);
                });
    }
}
