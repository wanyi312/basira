package com.basira.biz.watch;

import com.basira.biz.support.Json;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 区域：多边形 {@code {"polygon": [[lng, lat], ...]}} 或圆 {@code {"center": {"lat", "lng"}, "radius_km"}}。 */
public record Area(List<List<Double>> polygon, Double lat, Double lng, Double radiusKm) {

    @SuppressWarnings("unchecked")
    public static Area parse(Object raw, String field) {
        if (!(raw instanceof Map<?, ?> m)) {
            throw Json.bad(field);
        }
        if (m.get("polygon") instanceof List<?> pts) {
            if (pts.size() < 3 || pts.size() > 500) {
                throw Json.bad(field);
            }
            List<List<Double>> poly = new ArrayList<>();
            for (Object p : pts) {
                if (!(p instanceof List<?> xy) || xy.size() != 2) {
                    throw Json.bad(field);
                }
                double lng = Json.number(xy.get(0), field);
                double lat = Json.number(xy.get(1), field);
                if (Math.abs(lat) > 90 || Math.abs(lng) > 180) {
                    throw Json.bad(field);
                }
                poly.add(List.of(lng, lat));
            }
            return new Area(poly, null, null, null);
        }
        Map<String, Object> c = Json.map((Map<String, Object>) m, "center", true);
        Double lat = Json.number(c.get("lat"), field);
        Double lng = Json.number(c.get("lng"), field);
        Double r = Json.number(m.get("radius_km"), field);
        if (lat == null || lng == null || r == null || Math.abs(lat) > 90 || Math.abs(lng) > 180 || r <= 0 || r > 5000) {
            throw Json.bad(field);
        }
        return new Area(null, lat, lng, r);
    }

    public boolean contains(double plat, double plng) {
        return polygon != null ? Geo.inside(plat, plng, polygon) : Geo.km(lat, lng, plat, plng) <= radiusKm;
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        if (polygon != null) {
            m.put("polygon", polygon);
        } else {
            m.put("center", Map.of("lat", lat, "lng", lng));
            m.put("radius_km", radiusKm);
        }
        return m;
    }
}
