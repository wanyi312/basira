package com.basira.ntf.push;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * Redis 发布订阅：所有实例订阅同一个频道 {@code ntf:push}，各自投递给自己持有的连接。
 * 推送不做重发保证：实例当时不在线就丢弃，前端重连后主动拉取未读列表（《通知交付服务详细设计》4.2）。
 */
public class RedisPushBus implements PushBus {

    public static final String CHANNEL = "ntf:push";
    private static final Logger log = LoggerFactory.getLogger(RedisPushBus.class);

    private final StringRedisTemplate redis;
    private final RedisMessageListenerContainer container;
    private final ObjectMapper json;

    public RedisPushBus(StringRedisTemplate redis, RedisConnectionFactory factory, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
        this.container = new RedisMessageListenerContainer();
        this.container.setConnectionFactory(factory);
        this.container.afterPropertiesSet();
        this.container.start();
    }

    @Override
    public void publish(BusMessage message) {
        try {
            redis.convertAndSend(CHANNEL, json.writeValueAsString(message));
        } catch (Exception e) {
            log.warn("Cannot publish push {}: {}", message.kind(), e.toString());
        }
    }

    @Override
    public void subscribe(Consumer<BusMessage> listener) {
        container.addMessageListener((msg, pattern) -> {
            try {
                listener.accept(json.readValue(new String(msg.getBody(), StandardCharsets.UTF_8), BusMessage.class));
            } catch (Exception e) {
                log.warn("Bad push message: {}", e.toString());
            }
        }, new ChannelTopic(CHANNEL));
    }

    public void close() {
        container.stop();
    }
}
