package com.basira.source.collect;

import com.basira.source.config.SourceProperties;
import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * 采集调度（《信源服务详细设计》2.2）：每秒检查一次启用的信源，取得租约的信源到期时采集一轮；上一轮未结束时跳过（不叠加）。
 * 多个实例共同运行，信源按租约分配；调度状态（下次采集时间等）存在数据库中，接管的实例从同一位置继续。
 * <p>
 * 流式信源（STREAM）同样按租约分配，连接由 {@link StreamRunner} 管理：持有租约的实例保持长连接，失去租约或信源停用时断开。
 */
public class Collector implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(Collector.class);

    private final SourceRepository repo;
    private final AdapterRegistry adapters;
    private final FetchRunner runner;
    private final LeaseManager leases;
    private final Clock clock;
    private final SourceProperties.Collector cfg;
    private final String worker;
    private final Set<String> running = ConcurrentHashMap.newKeySet();
    private final Map<String, Instant> renewedAt = new ConcurrentHashMap<>();
    private final ExecutorService workers;
    private ScheduledExecutorService ticker;
    private StreamRunner streams;

    public void setStreamRunner(StreamRunner streams) {
        this.streams = streams;
    }
    private volatile boolean started;

    public Collector(SourceRepository repo, AdapterRegistry adapters, FetchRunner runner, LeaseManager leases, Clock clock,
                     SourceProperties.Collector cfg) {
        this.repo = repo;
        this.adapters = adapters;
        this.runner = runner;
        this.leases = leases;
        this.clock = clock;
        this.cfg = cfg;
        this.worker = cfg.getWorkerId() != null && !cfg.getWorkerId().isBlank() ? cfg.getWorkerId() : defaultWorkerId();
        this.workers = Executors.newFixedThreadPool(cfg.getThreads(), Thread.ofPlatform().name("src-fetch-", 0).factory());
    }

    public String worker() {
        return worker;
    }

    /** 一次调度检查。正常由定时器调用；测试中直接调用。 */
    public synchronized void tick() {
        Instant now = clock.instant();
        List<SourceRecord> enabled;
        try {
            enabled = repo.enabled();
        } catch (RuntimeException e) {
            log.warn("Cannot load sources: {}", e.getMessage());
            return;
        }
        Set<String> seen = new HashSet<>();
        for (SourceRecord s : enabled) {
            if (adapters.find(s.adapter()).isEmpty()) {
                continue;
            }
            if ("ON_DEMAND".equals(s.mode())) {
                continue; // 按需信源只在发起搜索时调用
            }
            boolean stream = "STREAM".equals(s.mode());
            if (stream && streams == null) {
                continue;
            }
            seen.add(s.id());
            if (!holdLease(s.id(), now)) {
                if (stream) {
                    streams.stop(s.id(), worker); // 租约被其他实例取得
                }
                continue;
            }
            if (stream) {
                streams.tick(s, worker, workers);
                continue;
            }
            if (!s.nextRunAt().isAfter(now) && running.add(s.id())) {
                workers.submit(() -> {
                    try {
                        runner.run(s, worker);
                    } catch (RuntimeException e) {
                        log.error("Source {} run crashed", s.id(), e);
                    } finally {
                        running.remove(s.id());
                    }
                });
            }
        }
        // 停用或删除的信源：释放租约
        for (String id : Set.copyOf(renewedAt.keySet())) {
            if (!seen.contains(id) && !running.contains(id)) {
                if (streams != null) {
                    streams.stop(id, worker);
                }
                leases.release(id, worker);
                renewedAt.remove(id);
            }
        }
    }

    private boolean holdLease(String id, Instant now) {
        Instant last = renewedAt.get(id);
        if (last != null && Duration.between(last, now).compareTo(cfg.getLeaseRenew()) < 0) {
            return true;
        }
        if (leases.acquire(id, worker, cfg.getLeaseTtl())) {
            renewedAt.put(id, now);
            return true;
        }
        renewedAt.remove(id);
        return false;
    }

    /** 等待正在进行的采集结束（测试用）。 */
    public boolean awaitIdle(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!running.isEmpty()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(20);
        }
        return true;
    }

    public Set<String> heldLeases() {
        return Set.copyOf(renewedAt.keySet());
    }

    @Override
    public void start() {
        if (cfg.isEnabled()) {
            ticker = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("src-collector").daemon().factory());
            ticker.scheduleWithFixedDelay(() -> {
                try {
                    tick();
                } catch (RuntimeException e) {
                    log.error("Collector tick failed", e);
                }
            }, 1000, cfg.getTick().toMillis(), TimeUnit.MILLISECONDS);
            log.info("Collector {} started", worker);
        }
        started = true;
    }

    @Override
    public void stop() {
        if (ticker != null) {
            ticker.shutdownNow();
        }
        if (streams != null) {
            streams.stopAll(worker);
        }
        workers.shutdown();
        try {
            workers.awaitTermination(20, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // 主动释放租约，其他实例立即接管，不必等 30 秒
        for (String id : renewedAt.keySet()) {
            try {
                leases.release(id, worker);
            } catch (RuntimeException ignored) {
                // 租约会自然过期
            }
        }
        renewedAt.clear();
        started = false;
    }

    @Override
    public boolean isRunning() {
        return started;
    }

    private static String defaultWorkerId() {
        try {
            return InetAddress.getLocalHost().getHostName() + "-" + UUID.randomUUID().toString().substring(0, 8);
        } catch (Exception e) {
            return "worker-" + UUID.randomUUID().toString().substring(0, 8);
        }
    }
}
