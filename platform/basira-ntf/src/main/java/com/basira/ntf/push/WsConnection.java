package com.basira.ntf.push;

import com.basira.sdk.context.BasiraContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

/** 一个 WebSocket 连接：所属账号、组织、会话、令牌到期时间、订阅的主题。 */
public final class WsConnection {

    /** 前端据此区分关闭原因：4001 会话被注销，4002 令牌到期，4003 连接数超限。 */
    public static final CloseStatus REVOKED = new CloseStatus(4001, "session revoked");
    public static final CloseStatus EXPIRED = new CloseStatus(4002, "token expired");
    public static final CloseStatus TOO_MANY = new CloseStatus(4003, "too many connections");
    public static final int MAX_SUBSCRIPTIONS = 50;

    private final WebSocketSession session;
    private final BasiraContext context;
    private final ObjectMapper json;
    private final Set<String> topics = ConcurrentHashMap.newKeySet();
    private volatile Instant expiresAt;
    private volatile boolean warned;

    public WsConnection(WebSocketSession raw, BasiraContext context, Instant expiresAt, ObjectMapper json) {
        this.session = new ConcurrentWebSocketSessionDecorator(raw, 10_000, 512 * 1024);
        this.context = context;
        this.expiresAt = expiresAt;
        this.json = json;
    }

    public String id() {
        return session.getId();
    }

    public String accountId() {
        return context.actorId();
    }

    public String orgId() {
        return context.orgId();
    }

    public String sessionId() {
        return context.sessionId();
    }

    public BasiraContext context() {
        return context;
    }

    /** 代管会话：只接收会话提醒和订阅的主题，不接收消息、待办（代管人员不能审批）。 */
    public boolean delegated() {
        return context.isDelegated();
    }

    public Instant expiresAt() {
        return expiresAt;
    }

    public void renew(Instant newExpiry) {
        this.expiresAt = newExpiry;
        this.warned = false;
    }

    public boolean markWarned() {
        boolean was = warned;
        warned = true;
        return !was;
    }

    public boolean subscribe(String topic) {
        if (topics.size() >= MAX_SUBSCRIPTIONS && !topics.contains(topic)) {
            return false;
        }
        topics.add(topic);
        return true;
    }

    public void unsubscribe(String topic) {
        topics.remove(topic);
    }

    public boolean subscribed(String topic) {
        return topics.contains(topic);
    }

    public boolean isOpen() {
        return session.isOpen();
    }

    public void send(Map<String, Object> payload) {
        if (!session.isOpen()) {
            return;
        }
        try {
            session.sendMessage(new TextMessage(json.writeValueAsString(payload)));
        } catch (IOException | RuntimeException e) {
            close(CloseStatus.SESSION_NOT_RELIABLE);
        }
    }

    public void close(CloseStatus status) {
        try {
            session.close(status);
        } catch (IOException ignored) {
            // 连接已断开
        }
    }
}
