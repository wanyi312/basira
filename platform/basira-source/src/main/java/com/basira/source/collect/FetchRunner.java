package com.basira.source.collect;

import com.basira.sdk.context.Orgs;
import com.basira.sdk.event.EventPublisher;
import com.basira.source.adapter.Checkpoints;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.FetchResult;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.SourceContext;
import com.basira.source.config.SourceProperties;
import com.basira.source.support.OrgScope;
import com.basira.source.text.TextIngest;
import com.basira.source.track.TrackPipeline;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 执行一个信源的一轮采集（《信源服务详细设计》2.2、3.1、3.2、4）：计费上限 → 取数据 → 归一化 → 去重入库或进入航迹流水线
 * → 保存检查点 → 记录本轮结果 → 计算健康状态，变化时发出 {@code source.health-changed}。
 * <p>
 * 公共信源的数据归 PUBLIC，在 PUBLIC 的服务上下文中处理。采集失败时只如实记录和告警，绝不补充模拟数据。
 */
public class FetchRunner {

    private static final Logger log = LoggerFactory.getLogger(FetchRunner.class);
    public static final String EVENTS = "source.events";

    public record Summary(String outcome, int fetched, int newItems, int duplicates, int rejected, String status,
                          String error) {
    }

    private final SourceRepository repo;
    private final AdapterRegistry adapters;
    private final TextIngest text;
    private final TrackPipeline tracks;
    private final EgressFactory egress;
    private final CredentialStore credentials;
    private final OrgScope orgScope;
    private final TransactionTemplate tx;
    private final EventPublisher events;
    private final Clock clock;
    private final SourceProperties.Collector cfg;
    private final String publicClassification;
    private com.basira.source.data.DataClient data;

    /** 批量导入的地理栅格写入数据/知识服务。 */
    public void setDataClient(com.basira.source.data.DataClient data) {
        this.data = data;
    }

    public FetchRunner(SourceRepository repo, AdapterRegistry adapters, TextIngest text, TrackPipeline tracks,
                       EgressFactory egress, CredentialStore credentials, OrgScope orgScope, PlatformTransactionManager tm,
                       EventPublisher events, Clock clock, SourceProperties props) {
        this.repo = repo;
        this.adapters = adapters;
        this.text = text;
        this.tracks = tracks;
        this.egress = egress;
        this.credentials = credentials;
        this.orgScope = orgScope;
        this.tx = new TransactionTemplate(tm);
        this.events = events;
        this.clock = clock;
        this.cfg = props.getCollector();
        this.publicClassification = props.getClassificationLevels().get(0);
    }

    public Summary run(SourceRecord s, String worker) {
        return orgScope.call(Orgs.PUBLIC, () -> doRun(s, worker));
    }

    public HealthProbe probe(SourceRecord s) {
        return orgScope.call(Orgs.PUBLIC, () -> {
            SourceAdapter a = adapters.find(s.adapter()).orElseThrow();
            return a.probe(context(s, egress.forSource(s)));
        });
    }

    private Summary doRun(SourceRecord s, String worker) {
        Instant started = clock.instant();
        LocalDate today = LocalDate.ofInstant(started, ZoneOffset.UTC);
        SourceAdapter adapter = adapters.find(s.adapter()).orElseThrow(() -> new IllegalStateException("No adapter " + s.adapter()));

        if (s.dailyCallLimit() != null && repo.callsOn(s.id(), today) >= s.dailyCallLimit()) {
            repo.insertRun(new SourceRepository.Run(s.id(), worker, started, started, "SKIPPED", 0, 0, 0, 0, null,
                    "Daily call limit reached"));
            repo.afterRun(s.id(), started.plus(s.period()), s.consecutiveFailures(), null, null);
            if (repo.markLimitNotified(s.id(), today)) {
                tx.executeWithoutResult(st -> events.publish(EVENTS, s.id(), "source.billing.limit-reached",
                        Map.of("source_id", s.id(), "source_name", s.name(), "limit", s.dailyCallLimit(), "day", today.toString())));
            }
            return new Summary("SKIPPED", 0, 0, 0, 0, s.status(), "Daily call limit reached");
        }

        EgressHttpClient http = egress.forSource(s);
        SourceContext ctx = context(s, http);
        int fetched = 0, fresh = 0, dups = 0, rejected = 0;
        String outcome;
        String error = null;
        Instant newest = null;
        Map<String, Object> detail = new LinkedHashMap<>();
        Duration next = s.period();
        int failures = s.consecutiveFailures();
        Instant success = null;
        try {
            FetchResult r = adapter.fetch(ctx, new Checkpoints(repo.checkpoints(s.id())));
            fetched = r.records().size();
            TextIngest.Origin origin = new TextIngest.Origin(Orgs.PUBLIC, s.id(), s.type(), s.reliability(), publicClassification);
            // 批量导入：同一图层、同一天的格子收齐后整体写入
            Map<String, List<Map<String, Object>>> cells = new LinkedHashMap<>();
            for (RawRecord raw : r.records()) {
                List<Normalized> items;
                try {
                    items = adapter.normalize(ctx, raw);
                } catch (RuntimeException e) {
                    rejected++;
                    continue;
                }
                for (Normalized n : items) {
                    switch (n) {
                        case Normalized.TextItem t -> {
                            switch (text.ingest(origin, t, x -> adapter.enrich(ctx, x))) {
                                case NEW, NEAR_DUPLICATE -> fresh++;
                                case DUPLICATE -> dups++;
                            }
                            if (t.publishedAt() != null && !t.publishedAt().isAfter(started)) {
                                newest = max(newest, t.publishedAt());
                            }
                        }
                        case Normalized.GeoCell g -> cells.computeIfAbsent(g.layer() + "|" + g.day(), k -> new java.util.ArrayList<>())
                                .add(Map.of("h3", g.h3(), "metrics", g.metrics()));
                        case Normalized.TrackPoint p -> {
                            if (tracks.accept(p) == TrackPipeline.Verdict.ACCEPTED) {
                                fresh++;
                                newest = max(newest, p.ts().isAfter(started) ? started : p.ts());
                            } else {
                                rejected++;
                            }
                        }
                    }
                }
            }
            for (Map.Entry<String, List<Map<String, Object>>> e : cells.entrySet()) {
                if (data == null) {
                    throw new IllegalStateException("Geo layer import is not configured");
                }
                String[] k = e.getKey().split("\\|");
                LocalDate day = LocalDate.parse(k[1]);
                data.putGeoLayer(Orgs.PUBLIC, k[0], day, s.id(), e.getValue());
                fresh += e.getValue().size();
                Instant endOfDay = day.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().minusSeconds(1);
                newest = max(newest, endOfDay.isAfter(started) ? started : endOfDay);
            }
            // 所有条目都已处理，才保存检查点：中途失败时下一轮会重新取到（重复的条目被去重）
            repo.saveCheckpoints(s.id(), r.checkpoints(), clock.instant());
            detail.putAll(r.detail());
            if (!r.partialErrors().isEmpty()) {
                detail.put("partial_errors", r.partialErrors());
            }
            outcome = r.partialErrors().isEmpty() ? "SUCCESS" : "PARTIAL";
            failures = 0;
            success = clock.instant();
        } catch (EgressHttp.RateLimitedException e) {
            outcome = "FAILED";
            error = e.getMessage();
            failures++;
            next = max(e.retryAfter(), s.period());
        } catch (Exception e) {
            outcome = "FAILED";
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
            failures++;
            // 指数退避：周期的 2^(n-1) 倍，最长 10 分钟（周期本身更长时按周期）
            long backoff = Math.min(cfg.getMaxBackoff().toSeconds(), 10L << Math.min(failures, 10));
            next = Duration.ofSeconds(Math.max(s.scheduleSeconds(), backoff));
            log.warn("Source {} fetch failed ({} in a row): {}", s.id(), failures, error);
        } finally {
            repo.addCalls(s.id(), today, http.calls());
        }
        Instant finished = clock.instant();
        repo.insertRun(new SourceRepository.Run(s.id(), worker, started, finished, outcome, fetched, fresh, dups, rejected,
                http.lastStatus(), error));
        repo.afterRun(s.id(), finished.plus(next), failures, success, newest);
        if (error != null) {
            detail.put("last_error", error);
        }
        String status = updateHealth(s, failures, newest, detail);
        return new Summary(outcome, fetched, fresh, dups, rejected, status, error);
    }

    /** 计算健康状态；变化时更新并发出事件（同一事务）。 */
    String updateHealth(SourceRecord s, int failures, Instant newest, Map<String, Object> detail) {
        SourceRecord cur = repo.find(s.id()).orElse(s);
        Instant lastItem = cur.lastItemAt() != null ? cur.lastItemAt() : newest;
        String status = HealthEvaluator.evaluate(cur, failures, repo.recentOutcomes(s.id(), cfg.getErrorWindow()), lastItem,
                clock.instant(), cfg.getOfflineAfterFailures(), cfg.getDegradedErrorRate());
        if (!status.equals(cur.status())) {
            Boolean changed = tx.execute(st -> {
                if (!repo.changeStatus(s.id(), cur.status(), status, detail, clock.instant())) {
                    return false;
                }
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("source_id", s.id());
                data.put("source_name", s.name());
                data.put("source_type", s.type());
                data.put("status", status);
                data.put("previous", cur.status());
                if (detail.get("last_error") != null) {
                    data.put("error", detail.get("last_error"));
                }
                if (detail.get("active_endpoint") != null) {
                    data.put("active_endpoint", detail.get("active_endpoint"));
                }
                events.publish(EVENTS, s.id(), "source.health-changed", data);
                return true;
            });
            if (Boolean.TRUE.equals(changed)) {
                log.info("Source {} status {} -> {}", s.id(), cur.status(), status);
            }
        } else if (!detail.isEmpty() || cur.statusDetail().size() > 0) {
            repo.updateDetail(s.id(), detail);
        }
        return status;
    }

    public SourceContext context(SourceRecord s, EgressHttp http) {
        List<SourceContext.Area> areas = repo.areasFor(s.id());
        return new SourceContext() {
            @Override
            public String sourceId() {
                return s.id();
            }

            @Override
            public String sourceName() {
                return s.name();
            }

            @Override
            public JsonNode config() {
                return s.config();
            }

            @Override
            public List<Area> areas() {
                return areas;
            }

            @Override
            public EgressHttp http() {
                return http;
            }

            @Override
            public Optional<String> credential() {
                return credentials.read(s.credentialRef());
            }

            @Override
            public Clock clock() {
                return clock;
            }
        };
    }

    private static Instant max(Instant a, Instant b) {
        return a == null || b.isAfter(a) ? b : a;
    }

    private static Duration max(Duration a, Duration b) {
        return a.compareTo(b) >= 0 ? a : b;
    }
}
