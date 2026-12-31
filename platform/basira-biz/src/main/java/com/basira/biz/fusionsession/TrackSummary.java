package com.basira.biz.fusionsession;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 航迹摘要（设计 11.1）：给 AI 研判的资料只用摘要，不送原始航迹点。
 * 点数、首末时间和位置、经纬度范围、高度和速度的极值、航程、出现过的呼号（最多 5 个）。
 */
public final class TrackSummary {

    private static final double R_KM = 6371.0;

    private TrackSummary() {
    }

    /** 点按时间排序（数据服务的返回顺序）；没有点时返回只有 {@code points=0} 的摘要。 */
    public static Map<String, Object> of(List<Map<String, Object>> points) {
        Map<String, Object> m = new LinkedHashMap<>();
        List<double[]> pos = new ArrayList<>();
        List<Map<String, Object>> kept = new ArrayList<>();
        for (Map<String, Object> p : points) {
            Double lat = num(p.get("lat"));
            Double lng = num(p.get("lng"));
            if (lat == null || lng == null || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
                continue;
            }
            pos.add(new double[] {lat, lng});
            kept.add(p);
        }
        m.put("points", kept.size());
        if (kept.isEmpty()) {
            return m;
        }
        Map<String, Object> first = kept.get(0);
        Map<String, Object> last = kept.get(kept.size() - 1);
        m.put("first_at", first.get("ts"));
        m.put("last_at", last.get("ts"));
        m.put("first", Map.of("lat", round(pos.get(0)[0], 4), "lng", round(pos.get(0)[1], 4)));
        m.put("last", Map.of("lat", round(pos.get(pos.size() - 1)[0], 4), "lng", round(pos.get(pos.size() - 1)[1], 4)));
        double s = 90, n = -90, w = 180, e = -180, km = 0;
        int jumps = 0;
        Integer altMax = null, altMin = null;
        Double spdMax = null;
        Set<String> callsigns = new LinkedHashSet<>();
        for (int i = 0; i < kept.size(); i++) {
            double[] p = pos.get(i);
            s = Math.min(s, p[0]);
            n = Math.max(n, p[0]);
            w = Math.min(w, p[1]);
            e = Math.max(e, p[1]);
            if (i > 0) {
                double d = haversine(pos.get(i - 1), p);
                // 跳点（推算地速不可能，多半是共用地址的另一架飞机或坏点）不计入航程
                if (jump(d, kept.get(i - 1).get("ts"), kept.get(i).get("ts"))) {
                    jumps++;
                } else {
                    km += d;
                }
            }
            Double alt = num(kept.get(i).get("altitude_ft"));
            if (alt != null) {
                altMax = altMax == null ? alt.intValue() : Math.max(altMax, alt.intValue());
                altMin = altMin == null ? alt.intValue() : Math.min(altMin, alt.intValue());
            }
            Double spd = num(kept.get(i).get("speed_kt"));
            if (spd != null) {
                spdMax = spdMax == null ? spd : Math.max(spdMax, spd);
            }
            if (kept.get(i).get("callsign") instanceof String c && !c.isBlank() && callsigns.size() < 5) {
                callsigns.add(c.strip());
            }
        }
        m.put("bbox", List.of(round(w, 3), round(s, 3), round(e, 3), round(n, 3)));
        m.put("altitude_ft_max", altMax);
        m.put("altitude_ft_min", altMin);
        m.put("speed_kt_max", spdMax == null ? null : round(spdMax, 1));
        m.put("distance_km", round(km, 1));
        if (jumps > 0) {
            m.put("position_jumps", jumps);
        }
        // 首点到末点的总方向（模型自己从坐标推算方向容易出错）
        if (kept.size() > 1 && haversine(pos.get(0), pos.get(pos.size() - 1)) >= 1) {
            double b = bearing(pos.get(0), pos.get(pos.size() - 1));
            m.put("overall_bearing_deg", (int) Math.round(b) % 360);
            m.put("overall_direction", COMPASS[(int) Math.round(b / 45) % 8]);
            m.put("straight_line_km", round(haversine(pos.get(0), pos.get(pos.size() - 1)), 1));
        }
        m.put("callsigns", new ArrayList<>(callsigns));
        return m;
    }

    /** 与航迹规则相同的跳点口径：距离至少 5 公里、推算地速超过 1500 节。 */
    static boolean jump(double km, Object fromTs, Object toTs) {
        if (km < 5) {
            return false;
        }
        try {
            long ms = java.time.Duration.between(java.time.Instant.parse(String.valueOf(fromTs)), java.time.Instant.parse(String.valueOf(toTs)))
                    .toMillis();
            return km / 1.852 / (Math.max(ms, 1000) / 3_600_000.0) > 1500;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static final String[] COMPASS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    /** 初始方位角（度，0 = 正北，顺时针）。 */
    static double bearing(double[] a, double[] b) {
        double la1 = Math.toRadians(a[0]);
        double la2 = Math.toRadians(b[0]);
        double dl = Math.toRadians(b[1] - a[1]);
        double y = Math.sin(dl) * Math.cos(la2);
        double x = Math.cos(la1) * Math.sin(la2) - Math.sin(la1) * Math.cos(la2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    public static double haversine(double[] a, double[] b) {
        double dLat = Math.toRadians(b[0] - a[0]);
        double dLng = Math.toRadians(b[1] - a[1]);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(a[0])) * Math.cos(Math.toRadians(b[0])) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * R_KM * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    private static double round(double v, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(v * f) / f;
    }

    private static Double num(Object v) {
        return v instanceof Number x ? x.doubleValue() : null;
    }
}
