package com.basira.data.track;

import com.basira.data.config.DataProperties;
import com.basira.data.domain.DataErrors;
import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 航迹点：消费 {@code source.track.batch} 写入，或补采时经 {@code POST /track-points:batch} 写入。
 * 按天分区；同一 (track_key, ts, source) 重复写入时忽略（消息至少投递一次）。
 */
public class TrackStore {

    private static final Set<String> KINDS = Set.of("AIR", "VESSEL");

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final DataProperties.Track cfg;
    private final DataProperties.Query query;
    private final Set<LocalDate> partitions = ConcurrentHashMap.newKeySet();
    private final boolean postgis;

    public TrackStore(JdbcTemplate jdbc, Clock clock, DataProperties props) {
        this.postgis = props.getExt().isPostgis();
        this.jdbc = jdbc;
        this.clock = clock;
        this.cfg = props.getTrack();
        this.query = props.getQuery();
    }

    public record Point(String trackKey, String trackKind, Instant ts, double lat, double lng, Integer altitudeFt,
                        Double speedKt, Double headingDeg, String callsign, String squawk, Integer nacp, String source,
                        String sourceId) {
    }

    /** 解析一个点；不合格时返回 null（信源服务已过滤坏点，这里只防御格式错误）。 */
    public static Point parse(Map<?, ?> m, String defaultKey, String defaultKind) {
        try {
            String key = m.get("track_key") != null ? m.get("track_key").toString() : defaultKey;
            String kind = m.get("track_kind") != null ? m.get("track_kind").toString() : defaultKind;
            Instant ts = Instant.parse(m.get("ts").toString());
            double lat = ((Number) m.get("lat")).doubleValue();
            double lng = ((Number) m.get("lng")).doubleValue();
            String source = m.get("source") == null ? null : m.get("source").toString();
            if (key == null || key.isBlank() || key.length() > 32 || !KINDS.contains(kind) || source == null
                    || source.length() > 24 || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
                return null;
            }
            return new Point(key, kind, ts, lat, lng, intOf(m.get("altitude_ft")), dblOf(m.get("speed_kt")),
                    dblOf(m.get("heading_deg")), cut(m.get("callsign"), 16), cut(m.get("squawk"), 8),
                    intOf(m.get("nacp")), source, cut(m.get("source_id"), 40));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 写入一批点（当前组织，通常是 PUBLIC）。返回新写入的条数。 */
    @Transactional
    public int insert(List<Point> points) {
        String org = Guard.write().orgId();
        if (points.isEmpty()) {
            return 0;
        }
        Instant now = clock.instant();
        List<Point> ok = points.stream().filter(p -> !p.ts().isAfter(now.plus(Duration.ofMinutes(5)))
                && p.ts().isAfter(now.minus(Duration.ofDays(cfg.getRetentionDays())))).toList();
        ensurePartitions(ok);
        int[][] r = jdbc.batchUpdate("""
                INSERT INTO da_track_point (org_id, track_key, track_kind, ts, lat, lng, altitude_ft, speed_kt, heading_deg,
                  callsign, squawk, nacp, source, source_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING""", ok, 500, (ps, p) -> {
            ps.setString(1, org);
            ps.setString(2, p.trackKey());
            ps.setString(3, p.trackKind());
            ps.setTimestamp(4, Sql.ts(p.ts()));
            ps.setDouble(5, p.lat());
            ps.setDouble(6, p.lng());
            ps.setObject(7, p.altitudeFt());
            ps.setObject(8, p.speedKt() == null ? null : p.speedKt().floatValue());
            ps.setObject(9, p.headingDeg() == null ? null : p.headingDeg().floatValue());
            ps.setString(10, p.callsign());
            ps.setString(11, p.squawk());
            ps.setObject(12, p.nacp());
            ps.setString(13, p.source());
            ps.setString(14, p.sourceId());
        });
        int n = 0;
        for (int[] b : r) {
            for (int x : b) {
                n += Math.max(0, x);
            }
        }
        return n;
    }

    /** {@code POST /track-points:batch}（补采）。 */
    @Transactional
    public Map<String, Object> batch(List<Map<String, Object>> raw) {
        if (raw == null || raw.isEmpty() || raw.size() > cfg.getMaxBatch()) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.track.batch", cfg.getMaxBatch()));
        }
        List<Point> pts = new ArrayList<>();
        int rejected = 0;
        for (Map<String, Object> m : raw) {
            Point p = parse(m, null, null);
            if (p == null) {
                rejected++;
            } else {
                pts.add(p);
            }
        }
        int inserted = insert(pts);
        return Map.of("inserted", inserted, "rejected", rejected, "duplicates", pts.size() - inserted);
    }

    private void ensurePartitions(List<Point> points) {
        Set<LocalDate> days = new TreeSet<>();
        for (Point p : points) {
            LocalDate d = p.ts().atZone(ZoneOffset.UTC).toLocalDate();
            if (!partitions.contains(d)) {
                days.add(d);
            }
        }
        for (LocalDate d : days) {
            jdbc.queryForObject("SELECT da_ensure_track_partitions(?, ?)::text", String.class, d, d);
            partitions.add(d);
        }
    }

    /** 定时：提前建好今天和之后两天的分区，删除超过保留期的分区。 */
    public void maintain() {
        LocalDate today = clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
        jdbc.queryForObject("SELECT da_ensure_track_partitions(?, ?)::text", String.class, today, today.plusDays(2));
        jdbc.queryForObject("SELECT da_drop_track_partitions(?)", Integer.class, cfg.getRetentionDays());
        partitions.removeIf(d -> d.isBefore(today.minusDays(cfg.getRetentionDays())));
    }

    /** 一段航迹，按时间排序。 */
    @Transactional(readOnly = true)
    public Map<String, Object> points(String trackKey, Instant from, Instant to) {
        Guard.dataOrg();
        window(from, to);
        Sql.timeout(jdbc, query.getStatementTimeoutMs());
        try {
            List<Map<String, Object>> rows = jdbc.query("""
                    SELECT * FROM da_track_point WHERE track_key = ? AND ts >= ? AND ts < ? ORDER BY ts LIMIT 10001""",
                    (rs, i) -> view(rs), trackKey, Sql.ts(from), Sql.ts(to));
            rows = withRetained(trackKey, from, to, rows);
            boolean truncated = rows.size() > 10000;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("track_key", trackKey);
            m.put("points", truncated ? rows.subList(0, 10000) : rows);
            m.put("truncated", truncated);
            return m;
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        }
    }

    /**
     * 补上保留的航迹段中的点（航迹点分区删除后仍可查看）。同一时刻、同一来源的点只保留一个；结果按时间排序。
     * 保留段在行级安全下只对登记它的组织（和 PUBLIC 的段对所有组织）可见。
     */
    private List<Map<String, Object>> withRetained(String trackKey, Instant from, Instant to, List<Map<String, Object>> live) {
        List<String> segs = jdbc.queryForList("""
                SELECT points::text FROM da_track_segment WHERE track_key = ? AND from_ts < ? AND to_ts > ? ORDER BY from_ts LIMIT 50""",
                String.class, trackKey, Sql.ts(to), Sql.ts(from));
        if (segs.isEmpty()) {
            return live;
        }
        Map<String, Map<String, Object>> byKey = new java.util.TreeMap<>();
        for (Map<String, Object> p : live) {
            byKey.put(p.get("ts") + "|" + p.get("source"), p);
        }
        for (String text : segs) {
            for (Map<String, Object> p : Sql.parseList(text)) {
                Instant ts = Instant.parse(String.valueOf(p.get("ts")));
                if (!ts.isBefore(from) && ts.isBefore(to)) {
                    Map<String, Object> m = new LinkedHashMap<>(p);
                    m.put("retained", true);
                    byKey.putIfAbsent(p.get("ts") + "|" + p.get("source"), m);
                }
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(byKey.values());
        out.sort(java.util.Comparator.comparing(p -> Instant.parse(String.valueOf(p.get("ts")))));
        return out;
    }

    /**
     * 保留一段航迹（{@code POST /tracks/{key}/segments}）：复制该时间段内当时的点，归调用方的组织所有。同一引用、同一航迹只保留一次，
     * 重复调用返回已有的段。时间段最长 {@code max-query-window}。
     */
    @Transactional
    public Map<String, Object> retain(String trackKey, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        Instant from = Sql.instantOrNull(in.get("from"));
        Instant to = Sql.instantOrNull(in.get("to"));
        window(from, to);
        String refType = in.get("ref_type") == null ? null : in.get("ref_type").toString();
        String refId = cut(in.get("ref_id"), 40);
        if (!java.util.Set.of("alert", "evidence", "report", "assessment", "corroboration").contains(refType) || refId == null || refId.isBlank()) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "ref"));
        }
        List<Map<String, Object>> existing = jdbc.queryForList("""
                SELECT id, point_count FROM da_track_segment WHERE org_id = ? AND ref_type = ? AND ref_id = ? AND track_key = ?""",
                ctx.orgId(), refType, refId, trackKey);
        if (!existing.isEmpty()) {
            return Map.of("id", existing.get(0).get("id"), "point_count", existing.get(0).get("point_count"), "created", false);
        }
        List<Map<String, Object>> pts = jdbc.query("""
                SELECT * FROM da_track_point WHERE track_key = ? AND ts >= ? AND ts < ? ORDER BY ts LIMIT 10000""",
                (rs, i) -> view(rs), trackKey, Sql.ts(from), Sql.ts(to));
        if (pts.isEmpty()) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.track.empty"));
        }
        for (Map<String, Object> p : pts) {
            p.remove("org_id");
        }
        String id = com.basira.sdk.core.id.Ids.next("TSG");
        jdbc.update("""
                INSERT INTO da_track_segment (id, org_id, track_key, track_kind, from_ts, to_ts, points, point_count, ref_type, ref_id,
                  reason, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, ctx.orgId(), trackKey, pts.get(0).get("track_kind"), Sql.ts(from), Sql.ts(to), Sql.jsonb(pts), pts.size(),
                refType, refId, cut(in.get("reason"), 500), ctx.actorId(), Sql.ts(clock.instant()));
        return Map.of("id", id, "point_count", pts.size(), "created", true);
    }

    /** 范围内各航迹在时间窗中的最后位置。 */
    @Transactional(readOnly = true)
    public Map<String, Object> area(double minLng, double minLat, double maxLng, double maxLat, Instant from, Instant to) {
        Guard.dataOrg();
        window(from, to);
        if (!com.basira.data.support.Geo.valid(minLng, minLat, maxLng, maxLat)) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "bbox"));
        }
        Sql.timeout(jdbc, query.getStatementTimeoutMs());
        try {
            List<Object> args = new java.util.ArrayList<>(List.of(Sql.ts(from), Sql.ts(to)));
            String box = com.basira.data.support.Geo.bbox("", postgis, minLng, minLat, maxLng, maxLat, args);
            List<Map<String, Object>> rows = jdbc.query("SELECT DISTINCT ON (track_key) * FROM da_track_point WHERE ts >= ? AND ts < ? AND "
                    + box + " ORDER BY track_key, ts DESC LIMIT 2001", (rs, i) -> view(rs), args.toArray());
            boolean truncated = rows.size() > 2000;
            return Map.of("tracks", truncated ? rows.subList(0, 2000) : rows, "truncated", truncated);
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        }
    }

    private void window(Instant from, Instant to) {
        if (from == null || to == null || !to.isAfter(from) || Duration.between(from, to).compareTo(cfg.getMaxQueryWindow()) > 0) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.track.window", cfg.getMaxQueryWindow().toHours()));
        }
    }

    private static Map<String, Object> view(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("track_key", rs.getString("track_key"));
        m.put("track_kind", rs.getString("track_kind"));
        m.put("ts", Sql.iso(rs, "ts"));
        m.put("lat", rs.getDouble("lat"));
        m.put("lng", rs.getDouble("lng"));
        m.put("altitude_ft", Sql.integer(rs, "altitude_ft"));
        m.put("speed_kt", Sql.dbl(rs, "speed_kt"));
        m.put("heading_deg", Sql.dbl(rs, "heading_deg"));
        m.put("callsign", rs.getString("callsign"));
        m.put("squawk", rs.getString("squawk"));
        m.put("nacp", Sql.integer(rs, "nacp"));
        m.put("source", rs.getString("source"));
        m.put("org_id", rs.getString("org_id"));
        return m;
    }

    private static Integer intOf(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    private static Double dblOf(Object v) {
        return v instanceof Number n ? n.doubleValue() : null;
    }

    private static String cut(Object v, int max) {
        if (v == null) {
            return null;
        }
        String s = v.toString();
        return s.length() > max ? s.substring(0, max) : s;
    }
}
