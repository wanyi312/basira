package com.basira.ntf.push;

import com.basira.ntf.config.NtfProperties;
import com.basira.sdk.core.crypto.TokenVerifier;
import com.basira.sdk.security.SessionRevocationChecker;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

@Configuration(proxyBeanMethods = false)
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final ObjectProvider<NtfWebSocketHandler> handler;

    public WebSocketConfig(ObjectProvider<NtfWebSocketHandler> handler) {
        this.handler = handler;
    }

    @Bean
    PushBus pushBus(NtfProperties props, ObjectProvider<StringRedisTemplate> redis,
                    ObjectProvider<RedisConnectionFactory> factory, ObjectMapper json) {
        return switch (props.getBus()) {
            case "redis" -> new RedisPushBus(redis.getObject(), factory.getObject(), json);
            case "memory" -> new MemoryPushBus();
            default -> throw new IllegalStateException("Unknown ntf.bus: " + props.getBus());
        };
    }

    @Bean
    PushHub pushHub(PushBus bus, NtfProperties props, Clock clock) {
        return new PushHub(bus, props.getWs().getMaxConnectionsPerAccount(), props.getWs().getExpiryWarning(), clock);
    }

    @Bean
    NtfWebSocketHandler ntfWebSocketHandler(PushHub hub, Pusher pusher, TokenVerifier verifier,
                                            SessionRevocationChecker revocation, ObjectMapper json) {
        return new NtfWebSocketHandler(hub, pusher, verifier, revocation, json);
    }

    @Bean
    ExpirySweeper expirySweeper(PushHub hub) {
        return new ExpirySweeper(hub);
    }

    static final class ExpirySweeper {
        private final PushHub hub;

        ExpirySweeper(PushHub hub) {
            this.hub = hub;
        }

        @Scheduled(fixedDelay = 5000)
        void sweep() {
            hub.sweepExpired();
        }
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        DefaultHandshakeHandler handshake = new DefaultHandshakeHandler();
        // 只回应 basira.v1，不回显令牌（网关已把令牌从子协议中移走）
        handshake.setSupportedProtocols("basira.v1");
        NtfWebSocketHandler h = handler.getObject();
        registry.addHandler(h, "/ws")
                .addInterceptors(h)
                .setHandshakeHandler(handshake)
                // 认证靠令牌而不是 Cookie，不存在跨站 WebSocket 劫持；经网关转发后 Origin 与 Host 不同，故不限来源
                .setAllowedOriginPatterns("*");
    }
}
