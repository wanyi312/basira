package com.basira.source.collect;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 单实例、测试用；同一进程内的多个采集器之间也有效。 */
public class MemoryLeaseManager implements LeaseManager {

    private record Lease(String worker, Instant until) {
    }

    private final Map<String, Lease> leases = new ConcurrentHashMap<>();
    private final Clock clock;

    public MemoryLeaseManager(Clock clock) {
        this.clock = clock;
    }

    @Override
    public boolean acquire(String sourceId, String worker, Duration ttl) {
        Instant now = clock.instant();
        Lease l = leases.compute(sourceId, (k, cur) ->
                cur == null || cur.worker().equals(worker) || cur.until().isBefore(now) ? new Lease(worker, now.plus(ttl)) : cur);
        return l.worker().equals(worker);
    }

    @Override
    public void release(String sourceId, String worker) {
        leases.computeIfPresent(sourceId, (k, cur) -> cur.worker().equals(worker) ? null : cur);
    }
}
