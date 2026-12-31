package com.basira.model.provider;

import com.basira.model.config.ModelProperties;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * 按提供方熔断（4.3）：最近 {@code window} 次调用失败率超过阈值（至少 {@code window} 次样本），或连续失败
 * {@code consecutiveFailures} 次时打开，{@code openFor} 后进入半开，放行一次试探：成功则关闭，失败则再次打开。
 * 状态在每个实例内存中维护；状态变化通过回调发出 {@code me.provider.health-changed}。
 */
public class CircuitBreakers {

    public enum State { CLOSED, OPEN, HALF_OPEN }

    private final ModelProperties.Breaker cfg;
    private final Clock clock;
    private final Map<String, Breaker> breakers = new ConcurrentHashMap<>();
    private volatile BiConsumer<String, State> listener = (id, s) -> { };

    public CircuitBreakers(ModelProperties.Breaker cfg, Clock clock) {
        this.cfg = cfg;
        this.clock = clock;
    }

    public void onStateChange(BiConsumer<String, State> l) {
        this.listener = l;
    }

    /** 当前是否允许调用该提供方。半开状态只放行一次试探。 */
    public boolean allow(String providerId) {
        return breaker(providerId).allow();
    }

    /** 只看状态，不占用半开的试探名额（路由筛选用）。 */
    public boolean isOpen(String providerId) {
        Breaker b = breakers.get(providerId);
        return b != null && b.blocked();
    }

    public State state(String providerId) {
        Breaker b = breakers.get(providerId);
        return b == null ? State.CLOSED : b.state();
    }

    public void success(String providerId) {
        breaker(providerId).record(true);
    }

    public void failure(String providerId) {
        breaker(providerId).record(false);
    }

    public void reset(String providerId) {
        breakers.remove(providerId);
    }

    public void resetAll() {
        breakers.clear();
    }

    private Breaker breaker(String id) {
        return breakers.computeIfAbsent(id, Breaker::new);
    }

    private final class Breaker {
        private final String id;
        private final Deque<Boolean> window = new ArrayDeque<>();
        private int consecutive;
        private State state = State.CLOSED;
        private Instant openedAt;
        private boolean probing;

        Breaker(String id) {
            this.id = id;
        }

        synchronized State state() {
            return state;
        }

        synchronized boolean blocked() {
            return state == State.OPEN && clock.instant().isBefore(openedAt.plus(cfg.getOpenFor()));
        }

        synchronized boolean allow() {
            if (state == State.OPEN) {
                if (clock.instant().isBefore(openedAt.plus(cfg.getOpenFor()))) {
                    return false;
                }
                state = State.HALF_OPEN;
                probing = false;
            }
            if (state == State.HALF_OPEN) {
                if (probing) {
                    return false;
                }
                probing = true;
            }
            return true;
        }

        void record(boolean ok) {
            State changed = null;
            synchronized (this) {
                if (state == State.HALF_OPEN) {
                    probing = false;
                    if (ok) {
                        state = State.CLOSED;
                        window.clear();
                        consecutive = 0;
                        changed = State.CLOSED;
                    } else {
                        state = State.OPEN;
                        openedAt = clock.instant();
                        changed = State.OPEN;
                    }
                } else if (state == State.CLOSED) {
                    window.addLast(ok);
                    while (window.size() > cfg.getWindow()) {
                        window.removeFirst();
                    }
                    consecutive = ok ? 0 : consecutive + 1;
                    long failures = window.stream().filter(x -> !x).count();
                    boolean rate = window.size() >= cfg.getWindow() && failures > cfg.getFailureRate() * window.size();
                    if (consecutive >= cfg.getConsecutiveFailures() || rate) {
                        state = State.OPEN;
                        openedAt = clock.instant();
                        changed = State.OPEN;
                    }
                }
            }
            if (changed != null) {
                listener.accept(id, changed);
            }
        }
    }
}
