package com.basira.source.collect;

import java.time.Clock;

/** 每分钟请求数限制（令牌桶，容量 = 每分钟请求数）。只有持有租约的实例采集，本地计数即可。 */
public class RateLimiter {

    private final int perMinute;
    private final Clock clock;
    private double tokens;
    private long refilledAt;

    public RateLimiter(int perMinute, Clock clock) {
        this.perMinute = perMinute;
        this.clock = clock;
        this.tokens = perMinute;
        this.refilledAt = clock.millis();
    }

    public static RateLimiter unlimited(Clock clock) {
        return new RateLimiter(0, clock);
    }

    public int perMinute() {
        return perMinute;
    }

    /** 取一个令牌，不够时等待（最多 60 秒）。 */
    public void acquire() {
        if (perMinute <= 0) {
            return;
        }
        long waitMs;
        synchronized (this) {
            long now = clock.millis();
            tokens = Math.min(perMinute, tokens + (now - refilledAt) * perMinute / 60_000.0);
            refilledAt = now;
            if (tokens >= 1) {
                tokens -= 1;
                return;
            }
            waitMs = (long) Math.ceil((1 - tokens) * 60_000.0 / perMinute);
            tokens -= 1; // 预留，等待后直接使用
        }
        try {
            Thread.sleep(Math.min(waitMs, 60_000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while rate limited", e);
        }
    }
}
