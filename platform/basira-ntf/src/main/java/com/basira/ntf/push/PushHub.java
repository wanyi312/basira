package com.basira.ntf.push;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** 本实例持有的 WebSocket 连接，以及广播消息到这些连接的投递。 */
public class PushHub {


    private final Map<String, Set<WsConnection>> byAccount = new ConcurrentHashMap<>();
    private final int maxPerAccount;
    private final Duration expiryWarning;
    private final Clock clock;

    public PushHub(PushBus bus, int maxPerAccount, Duration expiryWarning, Clock clock) {
        this.maxPerAccount = maxPerAccount;
        this.expiryWarning = expiryWarning;
        this.clock = clock;
        bus.subscribe(this::deliver);
    }

    /** @return false 表示该账号在本实例的连接数已达上限 */
    public boolean register(WsConnection c) {
        Set<WsConnection> set = byAccount.computeIfAbsent(c.accountId(), k -> ConcurrentHashMap.newKeySet());
        synchronized (set) {
            set.removeIf(x -> !x.isOpen());
            if (set.size() >= maxPerAccount) {
                return false;
            }
            set.add(c);
            return true;
        }
    }

    public void unregister(WsConnection c) {
        Set<WsConnection> set = byAccount.get(c.accountId());
        if (set != null) {
            set.remove(c);
            if (set.isEmpty()) {
                byAccount.remove(c.accountId(), set);
            }
        }
    }

    public int connectionCount() {
        return byAccount.values().stream().mapToInt(Set::size).sum();
    }

    void deliver(BusMessage m) {
        switch (m.kind()) {
            case "PUSH" -> m.pushes().forEach(t -> connections(t.accountId()).stream()
                    .filter(c -> !c.delegated())
                    .forEach(c -> c.send(t.payload())));
            case "TOPIC" -> all().stream()
                    .filter(c -> c.orgId().equals(m.orgId()) && c.subscribed(m.topic()))
                    .forEach(c -> c.send(m.payload()));
            case "CLOSE_SESSION" -> all().stream()
                    .filter(c -> m.sessionId().equals(c.sessionId()))
                    .forEach(c -> {
                        c.send(Map.of("type", "session", "state", "revoked", "reason", String.valueOf(m.reason())));
                        c.close(WsConnection.REVOKED);
                        unregister(c);
                    });
            default -> {
            }
        }
    }

    /** 定时调用：到期前提醒续期；到期未续的关闭（《通知交付服务详细设计》4.1）。 */
    public void sweepExpired() {
        Instant now = clock.instant();
        for (WsConnection c : all()) {
            if (!c.isOpen()) {
                unregister(c);
            } else if (!now.isBefore(c.expiresAt())) {
                c.send(Map.of("type", "session", "state", "expired"));
                c.close(WsConnection.EXPIRED);
                unregister(c);
            } else if (!now.isBefore(c.expiresAt().minus(expiryWarning)) && c.markWarned()) {
                c.send(Map.of("type", "session", "state", "expiring", "expires_at", c.expiresAt().toString()));
            }
        }
    }

    private Collection<WsConnection> connections(String accountId) {
        Set<WsConnection> s = byAccount.get(accountId);
        return s == null ? List.of() : s;
    }

    private List<WsConnection> all() {
        return byAccount.values().stream().flatMap(Set::stream).toList();
    }

}
