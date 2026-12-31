package com.basira.sdk.context.log;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * 所有服务（含网关）的 Kafka 客户端公共设置，在读取配置后、创建 Bean 前加入：
 * <ul>
 *   <li>消费者不自动建主题（{@code allow.auto.create.topics=false}）；主题都在部署中声明。</li>
 *   <li>设置了 {@code KAFKA_SASL_USERNAME} 时用 SCRAM-SHA-512 认证，每个服务一个账号（Strimzi KafkaUser），
 *       密码取自 {@code KAFKA_SASL_PASSWORD} 或 {@code KAFKA_SASL_PASSWORD_FILE}；
 *       协议 {@code KAFKA_SECURITY_PROTOCOL}，默认 SASL_PLAINTEXT（正式环境用 SASL_SSL）。</li>
 * </ul>
 * 服务自己的配置中已设置的同名项优先（本类的属性源优先级最低）。
 */
public class KafkaClientEnvironment implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment env, SpringApplication app) {
        Map<String, Object> p = new HashMap<>();
        p.put("spring.kafka.consumer.properties.allow.auto.create.topics", "false");
        String user = env.getProperty("KAFKA_SASL_USERNAME");
        if (user != null && !user.isBlank()) {
            String password = env.getProperty("KAFKA_SASL_PASSWORD");
            String file = env.getProperty("KAFKA_SASL_PASSWORD_FILE");
            if ((password == null || password.isBlank()) && file != null && !file.isBlank()) {
                try {
                    password = Files.readString(Path.of(file)).trim();
                } catch (IOException e) {
                    throw new IllegalStateException("Cannot read KAFKA_SASL_PASSWORD_FILE " + file, e);
                }
            }
            if (password == null || password.isBlank()) {
                throw new IllegalStateException("KAFKA_SASL_USERNAME is set but no password was given");
            }
            p.put("spring.kafka.security.protocol", env.getProperty("KAFKA_SECURITY_PROTOCOL", "SASL_PLAINTEXT"));
            p.put("spring.kafka.properties.sasl.mechanism", "SCRAM-SHA-512");
            p.put("spring.kafka.properties.sasl.jaas.config",
                    "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"" + escape(user.trim())
                            + "\" password=\"" + escape(password) + "\";");
        }
        env.getPropertySources().addLast(new MapPropertySource("basiraKafkaClient", p));
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
