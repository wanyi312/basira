package com.basira.data.geo;

import com.basira.data.domain.DataErrors;
import com.basira.data.support.Geo;
import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 地理栅格图层（3.1 {@code da_geo_layer}）。由信源服务按日写入（一天的数据整体替换）；分析员按日期查看。
 * <ul>
 *   <li>指标只能是数值或空（如 {@code good}、{@code bad}、{@code degraded_ratio}），最多 10 项。</li>
 *   <li>装了 h3 扩展（{@code data.ext.h3}）时写入格子中心，读取时返回格子边界，并支持按范围查询；否则只有格子编号和指标。</li>
 *   <li>公共图层（PUBLIC）所有组织可读；写入公共图层需要 {@code data.public:write}。</li>
 * </ul>
 */
public class GeoLayerService {

    static final Pattern LAYER = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    static final Pattern H3 = Pattern.compile("[0-9a-f]{15}");
    static final int MAX_CELLS = 50_000;
    static final int MAX_READ = 20_000;

    private final JdbcTemplate jdbc;
    private final boolean h3;
    private final Clock clock;

    public GeoLayerService(JdbcTemplate jdbc, boolean h3, Clock clock) {
        this.jdbc = jdbc;
        this.h3 = h3;
        this.clock = clock;
    }

    /** {@code PUT /geo-layers/{layer}/days/{day}}：{@code {"source_id", "cells": [{"h3", "metrics"}]}}，替换这一天的数据。 */
    @Transactional
    public Map<String, Object> put(String layer, String dayText, Map<String, Object> body) {
        BasiraContext ctx = Guard.write();
        checkLayer(layer);
        LocalDate day = day(dayText);
        Object src = body.get("source_id");
        if (!(src instanceof String sourceId) || sourceId.isBlank() || sourceId.length() > 40) {
            throw bad("source_id");
        }
        if (!(body.get("cells") instanceof List<?> cells) || cells.size() > MAX_CELLS) {
            throw bad("cells");
        }
        List<Object[]> rows = new ArrayList<>(cells.size());
        Timestamp now = Timestamp.from(clock.instant());
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (Object o : cells) {
            if (!(o instanceof Map<?, ?> c) || !(c.get("h3") instanceof String id) || !H3.matcher(id).matches() || !seen.add(id)) {
                throw bad("cells.h3");
            }
            if (!(c.get("metrics") instanceof Map<?, ?> m) || m.size() > 10
                    || m.values().stream().anyMatch(v -> v != null && !(v instanceof Number))
                    || m.keySet().stream().anyMatch(k -> !LAYER.matcher(String.valueOf(k)).matches())) {
                throw bad("cells.metrics");
            }
            rows.add(new Object[] {ctx.orgId(), layer, id, java.sql.Date.valueOf(day), Sql.jsonb(m), sourceId, now});
        }
        int deleted = jdbc.update("DELETE FROM da_geo_layer WHERE org_id = ? AND layer = ? AND day = ?", ctx.orgId(), layer,
                java.sql.Date.valueOf(day));
        String center = h3 ? "(h3_cell_to_lat_lng(?::h3index))[1], (h3_cell_to_lat_lng(?::h3index))[0]" : "NULL, NULL";
        String sql = "INSERT INTO da_geo_layer (org_id, layer, h3_index, day, metrics, source_id, updated_at, lat, lng) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, " + center + ")";
        if (h3) {
            rows.replaceAll(r -> new Object[] {r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[2], r[2]});
        }
        for (int i = 0; i < rows.size(); i += 1000) {
            jdbc.batchUpdate(sql, rows.subList(i, Math.min(rows.size(), i + 1000)));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("layer", layer);
        out.put("day", day.toString());
        out.put("cells", rows.size());
        out.put("replaced", deleted);
        return out;
    }

    /** {@code GET /geo-layers/{layer}/days}：有数据的日期（最近 90 天）。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> days(String layer) {
        Guard.dataOrg();
        checkLayer(layer);
        return jdbc.queryForList("""
                SELECT day, count(*) AS cells, max(updated_at) AS updated_at,
                  count(*) FILTER (WHERE (metrics->>'degraded_ratio')::float8 >= 0.1) AS flagged
                FROM da_geo_layer WHERE layer = ? GROUP BY day ORDER BY day DESC LIMIT 90""", layer).stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("day", r.get("day").toString());
            m.put("cells", r.get("cells"));
            m.put("flagged", r.get("flagged"));
            m.put("updated_at", ((Timestamp) r.get("updated_at")).toInstant().toString());
            return m;
        }).toList();
    }

    /**
     * {@code GET /geo-layers/{layer}?day=&min_ratio=&bbox=minLng,minLat,maxLng,maxLat}：一天的格子，按降级比例从高到低，
     * 最多 20000 个（超过时 {@code truncated}）。bbox 需要格子中心（h3 扩展），没有时返回 {@code bbox_ignored}。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> cells(String layer, String dayText, Double minRatio, String bbox, Integer limit) {
        Guard.dataOrg();
        checkLayer(layer);
        LocalDate day = day(dayText);
        int max = limit == null ? MAX_READ : Math.max(1, Math.min(MAX_READ, limit));
        List<Object> args = new ArrayList<>(List.of(layer, java.sql.Date.valueOf(day)));
        StringBuilder where = new StringBuilder("layer = ? AND day = ?");
        if (minRatio != null) {
            if (minRatio < 0 || minRatio > 1) {
                throw bad("min_ratio");
            }
            where.append(" AND (metrics->>'degraded_ratio')::float8 >= ?");
            args.add(minRatio);
        }
        boolean bboxIgnored = false;
        if (bbox != null && !bbox.isBlank()) {
            double[] b = parseBbox(bbox);
            if (h3) {
                where.append(" AND ").append(Geo.bbox("", false, b[0], b[1], b[2], b[3], args));
            } else {
                bboxIgnored = true;
            }
        }
        String boundary = h3 ? ", h3_cell_to_boundary(h3_index::h3index)::text AS boundary" : "";
        args.add(max + 1);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT org_id, h3_index, metrics::text AS metrics, lat, lng" + boundary
                + " FROM da_geo_layer WHERE " + where
                + " ORDER BY (metrics->>'degraded_ratio')::float8 DESC NULLS LAST, h3_index LIMIT ?", args.toArray());
        boolean truncated = rows.size() > max;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows.subList(0, Math.min(max, rows.size()))) {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("h3", r.get("h3_index"));
            c.put("org_id", r.get("org_id"));
            c.put("metrics", Sql.parse((String) r.get("metrics")));
            c.put("lat", r.get("lat"));
            c.put("lng", r.get("lng"));
            if (r.get("boundary") != null) {
                c.put("boundary", polygon((String) r.get("boundary")));
            }
            out.add(c);
        }
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("layer", layer);
        res.put("day", day.toString());
        res.put("geometry", h3);
        res.put("cells", out);
        res.put("truncated", truncated);
        if (bboxIgnored) {
            res.put("bbox_ignored", true);
        }
        return res;
    }

    /** PostgreSQL polygon 文本 "((x1,y1),(x2,y2),…)" → [[lng, lat], …]（闭合）。 */
    static List<List<Double>> polygon(String text) {
        List<List<Double>> ring = new ArrayList<>();
        String t = text.replace("(", "").replace(")", "");
        String[] parts = t.split(",");
        for (int i = 0; i + 1 < parts.length; i += 2) {
            ring.add(List.of(Double.parseDouble(parts[i].strip()), Double.parseDouble(parts[i + 1].strip())));
        }
        if (!ring.isEmpty() && !ring.get(0).equals(ring.get(ring.size() - 1))) {
            ring.add(ring.get(0));
        }
        return ring;
    }

    static double[] parseBbox(String s) {
        String[] p = s.split(",");
        if (p.length != 4) {
            throw bad("bbox");
        }
        try {
            double[] b = new double[4];
            for (int i = 0; i < 4; i++) {
                b[i] = Double.parseDouble(p[i].strip());
            }
            if (!Geo.valid(b[0], b[1], b[2], b[3])) {
                throw bad("bbox");
            }
            return b;
        } catch (NumberFormatException e) {
            throw bad("bbox");
        }
    }

    private static void checkLayer(String layer) {
        if (layer == null || !LAYER.matcher(layer).matches()) {
            throw bad("layer");
        }
    }

    private static LocalDate day(String s) {
        try {
            return LocalDate.parse(s);
        } catch (DateTimeParseException | NullPointerException e) {
            throw bad("day");
        }
    }

    static BasiraException bad(String field) {
        return new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", field));
    }
}
