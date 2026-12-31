package com.basira.source.collect;

import com.basira.sdk.context.Orgs;
import com.basira.source.adapter.Checkpoints;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.StreamSession;
import com.basira.source.config.SourceProperties;
import com.basira.source.support.OrgScope;
import com.basira.source.text.TextIngest;
import com.basira.source.track.TrackPipeline;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 流式信源的连接管理（《信源服务详细设计》2.2“断线重连”）。由 {@link Collector} 每秒调用，只处理本实例持有租约的信源：
 * <ul>
 *   <li>没有连接且到了 {@code next_run_at}：建立连接（在采集线程池上，不阻塞调度）。</li>
 *   <li>连接中：每个统计窗口（信源的 {@code schedule_seconds}）记一条采集记录（收到、新增、丢弃的条数），更新健康状态；
 *       超过 {@code stale-after}（或信源配置 {@code stale_seconds}）没有收到消息时主动断开重连。</li>
 *   <li>断开或连接失败：记一条失败记录，按 5 秒 × 2^(n-1) 退避重连，最长 {@code max-backoff}；连续失败达到阈值时进入 OFFLINE。
 *       连接稳定超过 1 分钟后断开的，连续失败从 1 重新计。对方正常关闭不计失败，5 秒后重连。</li>
 *   <li>停用、删除信源或失去租约：关闭连接，由取得租约的实例重新建立。</li>
 * </ul>
 * 流式信源的数据同样归 PUBLIC，在 PUBLIC 的服务上下文中处理；连接失败时只如实记录，不补充模拟数据。
 */
public class StreamRunner {

    private static final Logger log = LoggerFactory.getLogger(StreamRunner.class);
    static final Duration BASE_BACKOFF = Duration.ofSeconds(5);
    static final Duration STABLE_AFTER = Duration.ofMinutes(1);

    /** 一个连接的状态。 */
    static final class Active {
        final SourceRecord source;
        /** 在 open 返回后设置；open 过程中收到的消息已经计入统计（订阅后对方可能立即推送）。 */
        volatile StreamSession session;
        final EgressHttpClient http;
        final Instant connectedAt;
        final AtomicInteger fetched = new AtomicInteger();
        final AtomicInteger fresh = new AtomicInteger();
        final AtomicInteger dups = new AtomicInteger();
        final AtomicInteger rejected = new AtomicInteger();
        final AtomicReference<Instant> lastMessageAt = new AtomicReference<>();
        final AtomicReference<Instant> newest = new AtomicReference<>();
        volatile Instant windowStart;
        volatile String closeReason;

        Active(SourceRecord source, StreamSession session, EgressHttpClient http, Instant connectedAt) {
            this.source = source;
            this.session = session;
            this.http = http;
            this.connectedAt = connectedAt;
            this.windowStart = connectedAt;
        }
    }

    private final SourceRepository repo;
    private final AdapterRegistry adapters;
    private final FetchRunner runner;
    private final TextIngest text;
    private final TrackPipeline tracks;
    private final EgressFactory egress;
    private final OrgScope orgScope;
    private final Clock clock;
    private final SourceProperties.Collector cfg;
    private final String publicClassification;
    private final Map<String, Active> active = new ConcurrentHashMap<>();
    private final Set<String> starting = ConcurrentHashMap.newKeySet();

    public StreamRunner(SourceRepository repo, AdapterRegistry adapters, FetchRunner runner, TextIngest text, TrackPipeline tracks,
                        EgressFactory egress, OrgScope orgScope, Clock clock, SourceProperties props) {
        this.repo = repo;
        this.adapters = adapters;
        this.runner = runner;
        this.text = text;
        this.tracks = tracks;
        this.egress = egress;
        this.orgScope = orgScope;
        this.clock = clock;
        this.cfg = props.getCollector();
        this.publicClassification = props.getClassificationLevels().get(0);
    }

    /** 本实例持有租约的流式信源，每次调度检查调用一次。 */
    public void tick(SourceRecord s, String worker, ExecutorService pool) {
        Instant now = clock.instant();
        Active a = active.get(s.id());
        if (a != null) {
            if (a.session.closed().isDone()) {
                active.remove(s.id());
                disconnected(a, worker, now);
            } else if (stale(a, now)) {
                a.closeReason = "No data for " + staleAfter(a.source).toSeconds() + "s";
                log.warn("Stream {} stale, reconnecting", s.id());
                a.session.close();
            } else if (!now.isBefore(a.windowStart.plus(s.period()))) {
                flushWindow(a, worker, now);
            }
            return;
        }
        if (!s.nextRunAt().isAfter(now) && starting.add(s.id())) {
            pool.submit(() -> {
                try {
                    connect(s, worker);
                } catch (RuntimeException e) {
                    log.error("Stream {} connect crashed", s.id(), e);
                } finally {
                    starting.remove(s.id());
                }
            });
        }
    }

    /** 停用、删除或失去租约：关闭连接，记录本窗口的统计（不计失败）。 */
    public void stop(String sourceId, String worker) {
        Active a = active.remove(sourceId);
        if (a != null) {
            a.session.close();
            flushWindow(a, worker, clock.instant());
        }
    }

    public void stopAll(String worker) {
        for (String id : Set.copyOf(active.keySet())) {
            try {
                stop(id, worker);
            } catch (RuntimeException e) {
                log.warn("Stream {} stop failed: {}", id, e.toString());
            }
        }
    }

    public Set<String> connected() {
        return Set.copyOf(active.keySet());
    }

    public boolean isBusy(String sourceId) {
        return active.containsKey(sourceId) || starting.contains(sourceId);
    }

    // ---------------------------------------------------------------- 连接

    void connect(SourceRecord s, String worker) {
        orgScope.run(Orgs.PUBLIC, () -> {
            Instant started = clock.instant();
            SourceAdapter adapter = adapters.find(s.adapter()).orElseThrow();
            EgressHttpClient http = egress.forSource(s);
            Active a = new Active(s, null, http, started);
            TextIngest.Origin origin = new TextIngest.Origin(Orgs.PUBLIC, s.id(), s.type(), s.reliability(), publicClassification);
            try {
                StreamSession session = adapter.open(runner.context(s, http), new Checkpoints(repo.checkpoints(s.id())),
                        raw -> orgScope.run(Orgs.PUBLIC, () -> accept(a, adapter, origin, raw)));
                a.session = session;
                active.put(s.id(), a);
                Map<String, Object> detail = new LinkedHashMap<>(session.detail());
                detail.put("connected_at", started.toString());
                repo.updateDetail(s.id(), detail);
                log.info("Stream {} connected", s.id());
            } catch (Exception e) {
                String error = e instanceof EgressHttp.RateLimitedException ? e.getMessage()
                        : e.getClass().getSimpleName() + ": " + e.getMessage();
                int failures = s.consecutiveFailures() + 1;
                Instant now = clock.instant();
                Duration wait = e instanceof EgressHttp.RateLimitedException r ? max(r.retryAfter(), backoff(failures)) : backoff(failures);
                repo.addCalls(s.id(), LocalDate.ofInstant(started, ZoneOffset.UTC), http.calls());
                repo.insertRun(new SourceRepository.Run(s.id(), worker, started, now, "FAILED", 0, 0, 0, 0, http.lastStatus(), error));
                repo.afterRun(s.id(), now.plus(wait), failures, null, null);
                log.warn("Stream {} connect failed ({} in a row): {}", s.id(), failures, error);
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("last_error", error);
                runner.updateHealth(repo.find(s.id()).orElse(s), failures, null, detail);
            }
        });
    }

    private void accept(Active a, SourceAdapter adapter, TextIngest.Origin origin, RawRecord raw) {
        Instant now = clock.instant();
        a.lastMessageAt.set(now);
        a.fetched.incrementAndGet();
        List<Normalized> items;
        try {
            items = adapter.normalize(runner.context(a.source, a.http), raw);
        } catch (RuntimeException e) {
            a.rejected.incrementAndGet();
            return;
        }
        for (Normalized n : items) {
            switch (n) {
                case Normalized.TrackPoint p -> {
                    if (tracks.accept(p) == TrackPipeline.Verdict.ACCEPTED) {
                        a.fresh.incrementAndGet();
                        newest(a, p.ts().isAfter(now) ? now : p.ts());
                    } else {
                        a.rejected.incrementAndGet();
                    }
                }
                case Normalized.GeoCell g -> a.rejected.incrementAndGet(); // 流式信源不支持批量图层
                case Normalized.TextItem t -> {
                    switch (text.ingest(origin, t)) {
                        case NEW, NEAR_DUPLICATE -> a.fresh.incrementAndGet();
                        case DUPLICATE -> a.dups.incrementAndGet();
                    }
                    if (t.publishedAt() != null && !t.publishedAt().isAfter(now)) {
                        newest(a, t.publishedAt());
                    }
                }
            }
        }
    }

    private static void newest(Active a, Instant t) {
        a.newest.accumulateAndGet(t, (x, y) -> x == null || y.isAfter(x) ? y : x);
    }

    // ---------------------------------------------------------------- 统计与断开

    /** 记录一个统计窗口（连接正常）。 */
    void flushWindow(Active a, String worker, Instant now) {
        orgScope.run(Orgs.PUBLIC, () -> {
            Instant from = a.windowStart;
            a.windowStart = now;
            int fetched = a.fetched.getAndSet(0);
            int fresh = a.fresh.getAndSet(0);
            int dups = a.dups.getAndSet(0);
            int rejected = a.rejected.getAndSet(0);
            Instant newest = a.newest.getAndSet(null);
            repo.insertRun(new SourceRepository.Run(a.source.id(), worker, from, now, "SUCCESS", fetched, fresh, dups, rejected,
                    a.http.lastStatus(), null));
            repo.afterRun(a.source.id(), now, 0, now, newest);
            Map<String, Object> detail = new LinkedHashMap<>(a.session.detail());
            detail.put("connected_at", a.connectedAt.toString());
            detail.put("messages_last_window", fetched);
            runner.updateHealth(repo.find(a.source.id()).orElse(a.source), 0, newest, detail);
        });
    }

    private void disconnected(Active a, String worker, Instant now) {
        String error = a.closeReason;
        boolean normal = false;
        try {
            a.session.closed().join();
            normal = error == null;
        } catch (CompletionException | java.util.concurrent.CancellationException e) {
            Throwable c = e.getCause() == null ? e : e.getCause();
            if (error == null) {
                error = c.getClass().getSimpleName() + ": " + c.getMessage();
            }
        }
        String reason = error;
        boolean wasNormal = normal;
        orgScope.run(Orgs.PUBLIC, () -> {
            SourceRecord cur = repo.find(a.source.id()).orElse(a.source);
            boolean stable = !now.isBefore(a.connectedAt.plus(STABLE_AFTER));
            int failures = wasNormal ? 0 : (stable ? 1 : cur.consecutiveFailures() + 1);
            Instant newest = a.newest.getAndSet(null);
            repo.insertRun(new SourceRepository.Run(a.source.id(), worker, a.windowStart, now, wasNormal ? "SUCCESS" : "FAILED",
                    a.fetched.getAndSet(0), a.fresh.getAndSet(0), a.dups.getAndSet(0), a.rejected.getAndSet(0),
                    a.http.lastStatus(), reason));
            repo.addCalls(a.source.id(), LocalDate.ofInstant(a.connectedAt, ZoneOffset.UTC), a.http.calls());
            Duration wait = wasNormal ? BASE_BACKOFF : backoff(failures);
            repo.afterRun(a.source.id(), now.plus(wait), failures, null, newest);
            Map<String, Object> detail = new LinkedHashMap<>();
            if (reason != null) {
                detail.put("last_error", reason);
            }
            detail.put("disconnected_at", now.toString());
            runner.updateHealth(cur, failures, newest, detail);
            log.info("Stream {} disconnected ({}), reconnect in {}s", a.source.id(), reason == null ? "normal" : reason,
                    wait.toSeconds());
        });
    }

    private boolean stale(Active a, Instant now) {
        Instant last = a.lastMessageAt.get();
        Instant since = last == null ? a.connectedAt : last;
        return now.isAfter(since.plus(staleAfter(a.source)));
    }

    private Duration staleAfter(SourceRecord s) {
        long secs = s.config() == null ? 0 : s.config().path("stale_seconds").asLong(0);
        return secs > 0 ? Duration.ofSeconds(secs) : cfg.getStreamStaleAfter();
    }

    Duration backoff(int failures) {
        long secs = BASE_BACKOFF.toSeconds() << Math.min(Math.max(failures - 1, 0), 16);
        return Duration.ofSeconds(Math.min(secs, cfg.getMaxBackoff().toSeconds()));
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
