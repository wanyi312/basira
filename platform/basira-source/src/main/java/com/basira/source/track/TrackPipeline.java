package com.basira.source.track;

import com.basira.source.adapter.Normalized.TrackPoint;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 航迹点处理（《信源服务详细设计》3.2）：坏点过滤 → 按 track_key 分组 → 每 2 秒或累计 1000 点发出一批。
 * 同一批次窗口内 {@code (track_key, 秒)} 相同的点（多个来源报告同一架飞机）只保留精度最高（nacp 最大）的。
 * <p>
 * 只产出单个航迹点，不拼接航迹（S4）。为判断“速度超过物理上限”，按 track_key 记住最近接受的一个点（30 分钟内）。
 */
public class TrackPipeline {

    public enum Verdict { ACCEPTED, REJECTED }

    static final double AIR_MAX_KT = 1200;
    static final double VESSEL_MAX_KT = 60;
    private static final Duration FUTURE_TOLERANCE = Duration.ofMinutes(5);
    private static final Duration LAST_POINT_TTL = Duration.ofMinutes(30);
    private static final int MAX_TRACKED = 200_000;

    private record Last(Instant ts, double lat, double lng) {
    }

    private final TrackSink sink;
    private final Clock clock;
    private final int maxBatchPoints;
    private final Map<String, Last> last = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Last> e) {
            return size() > MAX_TRACKED;
        }
    };
    /** track_key → (秒 → 点) */
    private Map<String, Map<Long, TrackPoint>> buffer = new HashMap<>();
    private int buffered;

    public TrackPipeline(TrackSink sink, Clock clock, int maxBatchPoints) {
        this.sink = sink;
        this.clock = clock;
        this.maxBatchPoints = maxBatchPoints;
    }

    public synchronized Verdict accept(TrackPoint p) {
        Instant now = clock.instant();
        if (p.trackKey() == null || p.trackKey().isBlank() || p.ts() == null
                || !(p.lat() >= -90 && p.lat() <= 90) || !(p.lng() >= -180 && p.lng() <= 180)
                || (p.lat() == 0 && p.lng() == 0)
                || p.ts().isAfter(now.plus(FUTURE_TOLERANCE))) {
            return Verdict.REJECTED;
        }
        Last prev = last.get(p.trackKey());
        if (prev != null && Duration.between(prev.ts(), now).compareTo(LAST_POINT_TTL) < 0) {
            double hours = Duration.between(prev.ts(), p.ts()).toMillis() / 3_600_000.0;
            double nm = distanceNm(prev.lat(), prev.lng(), p.lat(), p.lng());
            double limit = "VESSEL".equals(p.trackKind()) ? VESSEL_MAX_KT : AIR_MAX_KT;
            if (hours > 0 && nm / hours > limit && nm > 1) {
                return Verdict.REJECTED;
            }
        }
        if (prev == null || !p.ts().isBefore(prev.ts())) {
            last.put(p.trackKey(), new Last(p.ts(), p.lat(), p.lng()));
        }
        long sec = p.ts().truncatedTo(ChronoUnit.SECONDS).getEpochSecond();
        Map<Long, TrackPoint> byKey = buffer.computeIfAbsent(p.trackKey(), k -> new HashMap<>());
        TrackPoint existing = byKey.get(sec);
        if (existing == null) {
            buffered++;
            byKey.put(sec, p);
        } else if (nacp(p) > nacp(existing)) {
            byKey.put(sec, p);
        }
        if (buffered >= maxBatchPoints) {
            flush();
        }
        return Verdict.ACCEPTED;
    }

    @Scheduled(fixedDelayString = "${source.track.flush-interval:2000}")
    public void flush() {
        Map<String, Map<Long, TrackPoint>> out;
        synchronized (this) {
            if (buffered == 0) {
                return;
            }
            out = buffer;
            buffer = new HashMap<>();
            buffered = 0;
        }
        for (var e : out.entrySet()) {
            List<TrackPoint> pts = new ArrayList<>(e.getValue().values());
            pts.sort(Comparator.comparing(TrackPoint::ts));
            List<Map<String, Object>> batch = new ArrayList<>(pts.size());
            for (TrackPoint p : pts) {
                batch.add(toMap(p));
            }
            sink.send(e.getKey(), pts.get(0).trackKind(), batch);
        }
    }

    static Map<String, Object> toMap(TrackPoint p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("track_key", p.trackKey());
        m.put("track_kind", p.trackKind());
        m.put("ts", p.ts().toString());
        m.put("lat", p.lat());
        m.put("lng", p.lng());
        put(m, "altitude_ft", p.altitudeFt());
        put(m, "speed_kt", p.speedKt());
        put(m, "heading_deg", p.headingDeg());
        put(m, "callsign", p.callsign());
        put(m, "squawk", p.squawk());
        put(m, "nacp", p.nacp());
        m.put("source", p.source());
        m.put("source_id", p.sourceId());
        put(m, "category", p.category());
        if (!p.archive()) {
            m.put("archive", false); // 只参与规则判断，数据服务不保存
        }
        return m;
    }

    private static void put(Map<String, Object> m, String k, Object v) {
        if (v != null) {
            m.put(k, v);
        }
    }

    private static int nacp(TrackPoint p) {
        return p.nacp() == null ? -1 : p.nacp();
    }

    /** 大圆距离（海里）。 */
    static double distanceNm(double lat1, double lng1, double lat2, double lng2) {
        double r = 3440.065;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(a)));
    }
}
