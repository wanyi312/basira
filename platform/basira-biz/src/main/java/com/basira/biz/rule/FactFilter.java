package com.basira.biz.rule;

import com.basira.biz.watch.Area;
import java.util.ArrayList;
import java.util.List;

/**
 * 试运行的预筛选：把“全部满足”规则中能在数据库里判断的条件写成 SQL，先筛掉明显不满足的事实，
 * 再逐条用 {@link RuleDef#matches} 精确判断。筛选只会多留、不会漏：
 * <ul>
 *   <li>文本字段等于、属于：{@code lower(facts->>'字段')} 比较；</li>
 *   <li>数值字段大于、小于：字段是数值时比较；</li>
 *   <li>位置：按区域的外接经纬度范围（跨 180° 经线或靠近两极时只筛纬度）。</li>
 * </ul>
 * “任一满足”规则、不等于、包含、正则不做预筛选。只用于航迹事实（每条事实的字段都是单值）。
 */
final class FactFilter {

    /** 能预筛选的航迹字段：文本、数值。 */
    private static final List<String> TEXT = List.of("track_kind", "category", "callsign", "squawk");
    private static final List<String> NUMBER = List.of("altitude_ft", "ground_speed_kt", "climb_fpm", "heading_change_deg", "gap_minutes");
    private static final double KM_PER_DEG = 111.32;

    final String sql;
    final List<Object> args;

    private FactFilter(String sql, List<Object> args) {
        this.sql = sql;
        this.args = args;
    }

    static FactFilter of(RuleDef def) {
        StringBuilder sql = new StringBuilder();
        List<Object> args = new ArrayList<>();
        if (def == null || !def.matchAll()) {
            return new FactFilter("", args);
        }
        for (RuleDef.Condition c : def.conditions()) {
            String f = c.field();
            if (TEXT.contains(f) && c.op().equals("eq") && c.value() instanceof String s) {
                sql.append(" AND lower(facts->>'").append(f).append("') = ?");
                args.add(s.toLowerCase());
            } else if (TEXT.contains(f) && c.op().equals("in") && c.value() instanceof List<?> l && !l.isEmpty()) {
                sql.append(" AND lower(facts->>'").append(f).append("') IN (").append("?,".repeat(l.size() - 1)).append("?)");
                l.forEach(v -> args.add(String.valueOf(v).toLowerCase()));
            } else if (NUMBER.contains(f) && (c.op().equals("gt") || c.op().equals("lt")) && c.value() instanceof Number n) {
                // CASE 保证先判断类型再转换（AND 的求值顺序不确定）
                sql.append(" AND CASE WHEN jsonb_typeof(facts->'").append(f).append("') = 'number' THEN (facts->>'").append(f)
                        .append("')::float8 ").append(c.op().equals("gt") ? ">" : "<").append(" ? ELSE false END");
                args.add(n.doubleValue());
            } else if (f.equals("position") && c.area() != null) {
                double[] b = bounds(c.area());
                String lat = "(facts->'position'->0->>0)::float8";
                String lng = "(facts->'position'->0->>1)::float8";
                sql.append(" AND CASE WHEN jsonb_typeof(facts->'position'->0->0) = 'number' AND jsonb_typeof(facts->'position'->0->1) = 'number' THEN ")
                        .append(lat).append(" BETWEEN ? AND ?");
                args.add(b[0]);
                args.add(b[1]);
                if (b.length == 4) {
                    sql.append(" AND ").append(lng).append(" BETWEEN ? AND ?");
                    args.add(b[2]);
                    args.add(b[3]);
                }
                sql.append(" ELSE false END");
            }
        }
        return new FactFilter(sql.toString(), args);
    }

    /** 外接范围 {纬度下限, 上限[, 经度下限, 上限]}，留少量余量；经度范围不可靠时只给纬度。 */
    static double[] bounds(Area a) {
        double latMin;
        double latMax;
        double lngMin;
        double lngMax;
        if (a.polygon() != null) {
            latMin = 90;
            latMax = -90;
            lngMin = 180;
            lngMax = -180;
            for (List<Double> p : a.polygon()) {
                lngMin = Math.min(lngMin, p.get(0));
                lngMax = Math.max(lngMax, p.get(0));
                latMin = Math.min(latMin, p.get(1));
                latMax = Math.max(latMax, p.get(1));
            }
            if (lngMax - lngMin > 180) {
                return new double[] {latMin - 0.01, latMax + 0.01}; // 可能跨 180° 经线
            }
            return new double[] {latMin - 0.01, latMax + 0.01, lngMin - 0.01, lngMax + 0.01};
        }
        double dLat = a.radiusKm() / KM_PER_DEG * 1.01 + 0.01;
        latMin = a.lat() - dLat;
        latMax = a.lat() + dLat;
        double maxAbsLat = Math.max(Math.abs(latMin), Math.abs(latMax));
        if (maxAbsLat >= 89) {
            return new double[] {latMin, latMax};
        }
        double dLng = a.radiusKm() / (KM_PER_DEG * Math.cos(Math.toRadians(maxAbsLat))) * 1.01 + 0.01;
        lngMin = a.lng() - dLng;
        lngMax = a.lng() + dLng;
        if (lngMin < -180 || lngMax > 180) {
            return new double[] {latMin, latMax};
        }
        return new double[] {latMin, latMax, lngMin, lngMax};
    }
}
