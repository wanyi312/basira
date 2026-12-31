package com.basira.gateway.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import reactor.core.publisher.Mono;

/** 内存实现，只用于测试和单实例开发：多实例时各自计数，吊销名单也不会同步。 */
public class MemoryGatewayStore implements GatewayStore {

    private final Clock clock;
    private final Set<String> revoked = ConcurrentHashMap.newKeySet();
    private final Map<String, double[]> buckets = new ConcurrentHashMap<>();
    private volatile boolean down;

    public MemoryGatewayStore(Clock clock) {
        this.clock = clock;
    }

    public void revoke(String sessionId) {
        revoked.add(sessionId);
    }

    /** 测试用：模拟存储不可用。 */
    public void setDown(boolean down) {
        this.down = down;
    }

    public void clear() {
        revoked.clear();
        buckets.clear();
    }

    @Override
    public Mono<Boolean> isRevoked(String sessionId) {
        return down ? Mono.error(new IllegalStateException("store down")) : Mono.just(revoked.contains(sessionId));
    }

    @Override
    public Mono<Acquire> acquire(String key, int capacity, Duration refill) {
        if (down) {
            return Mono.error(new IllegalStateException("store down"));
        }
        long now = clock.millis();
        double perToken = Math.max(1, refill.toMillis());
        double[] b = buckets.computeIfAbsent(key, k -> new double[] {capacity, now});
        synchronized (b) {
            b[0] = Math.min(capacity, b[0] + Math.max(0, now - b[1]) / perToken);
            b[1] = now;
            if (b[0] >= 1) {
                b[0] -= 1;
                return Mono.just(new Acquire(true, 0));
            }
            return Mono.just(new Acquire(false, (long) Math.ceil((1 - b[0]) * perToken)));
        }
    }
}
