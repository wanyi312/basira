package com.basira.gateway.audit;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 按 IP 统计每分钟的令牌校验失败次数，超过阈值时只报告一次（每个 IP 每分钟最多一条审计事件）。
 * 各网关实例分别计数：试探请求分散到多个实例时可能漏报，作为提示信息可以接受。
 */
public class ProbeCounter {

    private static final int MAX_TRACKED = 100_000;

    private record Window(long minute, int count) {
    }

    private final Clock clock;
    private final int threshold;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    public ProbeCounter(Clock clock, int threshold) {
        this.clock = clock;
        this.threshold = threshold;
    }

    /** 记一次失败；返回本分钟的失败数，恰好超过阈值的那一次返回正数，其余返回 0。 */
    public int fail(String ip) {
        long minute = clock.millis() / 60_000;
        if (windows.size() > MAX_TRACKED) {
            windows.values().removeIf(w -> w.minute() < minute);
        }
        Window w = windows.merge(ip, new Window(minute, 1),
                (old, one) -> old.minute() == minute ? new Window(minute, old.count() + 1) : one);
        return w.count() == threshold + 1 ? w.count() : 0;
    }
}
