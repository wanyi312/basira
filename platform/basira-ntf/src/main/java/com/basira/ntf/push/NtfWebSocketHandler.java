package com.basira.ntf.push;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.crypto.TokenVerifier;
import com.basira.sdk.security.SessionRevocationChecker;
import com.basira.sdk.security.TokenClaims;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Set;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

/**
 * WebSocket 连接 {@code /ws}（《通知交付服务详细设计》第 4 章）。握手请求先经过 SDK 的令牌过滤器（网关已把子协议中的令牌改写为
 * Authorization），这里取出上下文和令牌到期时间。客户端消息：
 * <ul>
 *   <li>{@code {"type":"ping"}}</li>
 *   <li>{@code {"type":"reauth","token":"..."}}：同一会话的新令牌，延长连接</li>
 *   <li>{@code {"type":"subscribe","topic":"task","id":"TSK-1"}}、{@code {"type":"subscribe","topic":"alerts"}}，以及 unsubscribe</li>
 * </ul>
 * 订阅只会收到本组织的事件：推送时按组织过滤，订阅其他组织的任务收不到任何内容。
 */
public class NtfWebSocketHandler extends TextWebSocketHandler implements HandshakeInterceptor {

    static final String CTX = "basira.ctx";
    static final String EXP = "basira.exp";

    private final PushHub hub;
    private final Pusher pusher;
    private final TokenVerifier verifier;
    private final SessionRevocationChecker revocation;
    private final ObjectMapper json;
    private final Map<String, WsConnection> connections = new java.util.concurrent.ConcurrentHashMap<>();

    public NtfWebSocketHandler(PushHub hub, Pusher pusher, TokenVerifier verifier, SessionRevocationChecker revocation,
                               ObjectMapper json) {
        this.hub = hub;
        this.pusher = pusher;
        this.verifier = verifier;
        this.revocation = revocation;
        this.json = json;
    }

    // ---------- 握手 ----------

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
                                   Map<String, Object> attributes) {
        BasiraContext ctx = ContextHolder.current().orElse(null);
        String auth = request.getHeaders().getFirst("Authorization");
        if (ctx == null || ctx.isService() || ctx.sessionId() == null || auth == null || !auth.startsWith("Bearer ")) {
            response.setStatusCode(org.springframework.http.HttpStatus.UNAUTHORIZED);
            return false;
        }
        Object exp = verifier.verify(auth.substring(7)).get("exp");
        attributes.put(CTX, ctx);
        attributes.put(EXP, exp instanceof Date d ? d.toInstant() : Instant.now());
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler wsHandler,
                               Exception exception) {
        // 无需处理
    }

    // ---------- 连接 ----------

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        BasiraContext ctx = (BasiraContext) session.getAttributes().get(CTX);
        WsConnection c = new WsConnection(session, ctx, (Instant) session.getAttributes().get(EXP), json);
        if (!hub.register(c)) {
            c.send(Map.of("type", "error", "code", "NTF-LIMIT-0001"));
            c.close(WsConnection.TOO_MANY);
            return;
        }
        connections.put(session.getId(), c);
        if (!c.delegated()) {
            // 连接成功后先推送一次计数；前端随后主动拉取未读列表
            ContextHolder.runWith(ctx, () -> pusher.counters(Set.of(c.accountId()))
                    .forEach(t -> c.send(t.payload())));
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        WsConnection c = connections.remove(session.getId());
        if (c != null) {
            hub.unregister(c);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        WsConnection c = connections.get(session.getId());
        if (c == null) {
            return;
        }
        JsonNode m;
        try {
            m = json.readTree(message.getPayload());
        } catch (Exception e) {
            c.send(Map.of("type", "error", "code", "BAD_MESSAGE"));
            return;
        }
        switch (m.path("type").asText()) {
            case "ping" -> c.send(Map.of("type", "pong"));
            case "reauth" -> reauth(c, m.path("token").asText(null));
            case "subscribe", "unsubscribe" -> {
                String topic = topic(m);
                if (topic == null) {
                    c.send(Map.of("type", "error", "code", "BAD_TOPIC"));
                } else if ("unsubscribe".equals(m.path("type").asText())) {
                    c.unsubscribe(topic);
                } else if (!c.subscribe(topic)) {
                    c.send(Map.of("type", "error", "code", "TOO_MANY_SUBSCRIPTIONS"));
                } else {
                    c.send(Map.of("type", "subscribed", "topic", topic));
                }
            }
            default -> c.send(Map.of("type", "error", "code", "BAD_MESSAGE"));
        }
    }

    /** 新令牌必须属于同一账号、同一会话，且会话未被注销。 */
    private void reauth(WsConnection c, String token) {
        try {
            Map<String, Object> raw = verifier.verify(token);
            TokenClaims claims = TokenClaims.from(raw);
            Object exp = raw.get("exp");
            if (!c.accountId().equals(claims.subject()) || !java.util.Objects.equals(c.sessionId(), claims.sessionId())
                    || revocation.isRevoked(claims.sessionId()) || !(exp instanceof Date d)) {
                c.send(Map.of("type", "reauth", "ok", false));
                return;
            }
            c.renew(d.toInstant());
            c.send(Map.of("type", "reauth", "ok", true, "expires_at", d.toInstant().toString()));
        } catch (RuntimeException e) {
            c.send(Map.of("type", "reauth", "ok", false));
        }
    }

    /** 任务进度 task:&lt;任务 ID&gt;；告警流 alerts。 */
    static String topic(JsonNode m) {
        String t = m.path("topic").asText();
        String id = m.path("id").asText("");
        if ("task".equals(t) && id.matches("[A-Za-z0-9_-]{1,64}")) {
            return "task:" + id;
        }
        return "alerts".equals(t) ? "alerts" : null;
    }
}
