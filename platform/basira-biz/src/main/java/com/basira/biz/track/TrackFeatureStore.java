package com.basira.biz.track;

import com.basira.biz.support.Sql;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/** 航迹特征的保存和查询（biz_track_feature）。同一航迹同一特征，间隔不超过 MERGE_GAP 的命中并成一段。 */
public class TrackFeatureStore {

    static final Duration MERGE_GAP = Duration.ofMinutes(15);
    static final Duration RETENTION = Duration.ofDays(30);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();

    public TrackFeatureStore(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 一次命中；lat、lng 为命中点的位置（没有时为 null）。 */
    public record Hit(String feature, Instant ts, Map<String, Object> detail, Double lat, Double lng) {
        public Hit(String feature, Instant ts, Map<String, Object> detail) {
            this(feature, ts, detail, null, null);
        }
    }

    /** 某条航迹在一段时间内的特征（按地点找候选航迹的结果）。 */
    public record Nearby(String trackKey, String kind, Set<String> features, double minLat, double maxLat, double minLng, double maxLng) {
    }

    /** 写入一批命中（同一航迹，按时间排好）。 */
    public void record(String trackKey, String kind, List<Hit> hits) {
        Map<String, List<Hit>> byFeature = new LinkedHashMap<>();
        for (Hit h : hits) {
            byFeature.computeIfAbsent(h.feature(), k -> new ArrayList<>()).add(h);
        }
        for (Map.Entry<String, List<Hit>> e : byFeature.entrySet()) {
            Long id = null;
            Instant to = null;
            List<Map<String, Object>> last = jdbc.queryForList("""
                    SELECT id, to_ts FROM biz_track_feature WHERE track_key = ? AND feature = ? ORDER BY to_ts DESC LIMIT 1""",
                    trackKey, e.getKey());
            if (!last.isEmpty()) {
                id = ((Number) last.get(0).get("id")).longValue();
                to = ((java.sql.Timestamp) last.get(0).get("to_ts")).toInstant();
            }
            for (Hit h : e.getValue()) {
                if (id != null && !h.ts().isAfter(to.plus(MERGE_GAP))) {
                    if (h.ts().isAfter(to)) {
                        jdbc.update("""
                                UPDATE biz_track_feature SET to_ts = ?, points = points + 1, detail = coalesce(?::jsonb, detail),
                                  min_lat = least(min_lat, ?), max_lat = greatest(max_lat, ?), min_lng = least(min_lng, ?), max_lng = greatest(max_lng, ?)
                                WHERE id = ?""", Sql.ts(h.ts()), detail(h), h.lat(), h.lat(), h.lng(), h.lng(), id);
                        to = h.ts();
                    }
                } else {
                    id = jdbc.queryForObject("""
                            INSERT INTO biz_track_feature (track_key, track_kind, feature, from_ts, to_ts, detail, min_lat, max_lat, min_lng, max_lng)
                            VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?) RETURNING id""", Long.class, trackKey, kind, h.feature(), Sql.ts(h.ts()),
                            Sql.ts(h.ts()), detail(h), h.lat(), h.lat(), h.lng(), h.lng());
                    to = h.ts();
                }
            }
        }
    }

    /** 与时间段 [from, to] 有重叠的特征。 */
    public List<Map<String, Object>> list(String trackKey, Instant from, Instant to) {
        return jdbc.queryForList("""
                SELECT feature, from_ts, to_ts, points, detail::text AS detail FROM biz_track_feature
                WHERE track_key = ? AND to_ts >= ? AND from_ts <= ? ORDER BY from_ts LIMIT 500""",
                trackKey, Sql.ts(from), Sql.ts(to)).stream().map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("feature", r.get("feature"));
                    m.put("from", ((java.sql.Timestamp) r.get("from_ts")).toInstant().toString());
                    m.put("to", ((java.sql.Timestamp) r.get("to_ts")).toInstant().toString());
                    m.put("points", r.get("points"));
                    m.put("detail", parse((String) r.get("detail")));
                    return m;
                }).toList();
    }

    /** 某条航迹在 [from, to] 内出现过的特征（编码）。 */
    public Set<String> features(String trackKey, Instant from, Instant to) {
        return new java.util.TreeSet<>(jdbc.queryForList("""
                SELECT DISTINCT feature FROM biz_track_feature WHERE track_key = ? AND to_ts >= ? AND from_ts <= ?""",
                String.class, trackKey, Sql.ts(from), Sql.ts(to)));
    }

    /**
     * 该航迹在 [from, to] 内、出现位置离 (lat, lng) 不超过 km 公里的特征（按每段命中的经纬度框计算）。
     * 没有位置的旧记录不算：无法判断是不是在这个地点附近。
     */
    public Set<String> featuresNear(String trackKey, double lat, double lng, double km, Instant from, Instant to) {
        Set<String> out = new java.util.TreeSet<>();
        jdbc.query("""
                SELECT feature, min_lat, max_lat, min_lng, max_lng FROM biz_track_feature
                WHERE track_key = ? AND to_ts >= ? AND from_ts <= ? AND min_lat IS NOT NULL""", rs -> {
            Nearby n = new Nearby(trackKey, null, Set.of(), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4), rs.getDouble(5));
            if (boxKm(n, lat, lng) <= km) {
                out.add(rs.getString(1));
            }
        }, trackKey, Sql.ts(from), Sql.ts(to));
        return out;
    }

    /**
     * [from, to] 内、特征出现位置在 (lat, lng) 周围 km 公里范围（按经纬度近似）内的航迹，最多 limit 条，按离该点的距离排序。
     * 返回的特征是范围内出现的特征。
     */
    public List<Nearby> near(double lat, double lng, double km, Instant from, Instant to, int limit) {
        double dLat = km / 111.0;
        double dLng = km / (111.0 * Math.max(Math.cos(Math.toRadians(lat)), 0.1));
        List<Nearby> out = new ArrayList<>();
        jdbc.query("""
                SELECT track_key, track_kind, min(min_lat) a, max(max_lat) b, min(min_lng) c, max(max_lng) d,
                       array_agg(DISTINCT feature) f FROM biz_track_feature
                WHERE to_ts >= ? AND from_ts <= ? AND max_lat >= ? AND min_lat <= ? AND max_lng >= ? AND min_lng <= ?
                GROUP BY track_key, track_kind LIMIT 2000""", rs -> {
            out.add(new Nearby(rs.getString(1), rs.getString(2), new java.util.TreeSet<>(Sql.strings(rs, "f")), rs.getDouble(3),
                    rs.getDouble(4), rs.getDouble(5), rs.getDouble(6)));
        }, Sql.ts(from), Sql.ts(to), lat - dLat, lat + dLat, lng - dLng, lng + dLng);
        out.sort(java.util.Comparator.comparingDouble(n -> boxKm(n, lat, lng)));
        return out.subList(0, Math.min(limit, out.size()));
    }

    /** 点到范围（经纬度框）的近似距离（公里）；点在框内为 0。 */
    static double boxKm(Nearby n, double lat, double lng) {
        double cLat = Math.max(n.minLat(), Math.min(n.maxLat(), lat));
        double cLng = Math.max(n.minLng(), Math.min(n.maxLng(), lng));
        return com.basira.biz.fusionsession.TrackSummary.haversine(new double[] {lat, lng}, new double[] {cLat, cLng});
    }

    public int purge() {
        return jdbc.update("DELETE FROM biz_track_feature WHERE to_ts < ?", Sql.ts(clock.instant().minus(RETENTION)));
    }

    private String detail(Hit h) {
        if (h.detail() == null || h.detail().isEmpty()) {
            return null;
        }
        try {
            return json.writeValueAsString(h.detail());
        } catch (Exception e) {
            return null;
        }
    }

    private Object parse(String s) {
        if (s == null) {
            return Map.of();
        }
        try {
            return json.readValue(s, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }
}
