package com.basira.source.adapter.ais;

import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.SourceContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AIS 公共处理（ITU-R M.1371 的“不可用”取值、采集区域换算）。船舶的航迹键是 9 位 MMSI（与 ADS-B 的 6 位十六进制地址不会重复），
 * 航迹类型 VESSEL，单位：速度节、航向度；高度为空。
 */
public final class Ais {

    public static final String KIND = "VESSEL";
    private static final double KM_PER_DEG_LAT = 111.32;

    private Ais() {
    }

    /** 包围盒 [[南, 西], [北, 东]]（纬度, 经度）。 */
    record Box(double south, double west, double north, double east) {
    }

    /** 采集区域（中心点 + 半径）→ 包围盒；跨越 ±180° 经线时拆成两个。 */
    static List<Box> boxes(List<SourceContext.Area> areas) {
        List<Box> out = new ArrayList<>();
        for (SourceContext.Area a : areas) {
            double dLat = a.radiusKm() / KM_PER_DEG_LAT;
            double cos = Math.max(0.01, Math.cos(Math.toRadians(a.lat())));
            double dLng = Math.min(180, a.radiusKm() / (KM_PER_DEG_LAT * cos));
            double s = Math.max(-90, a.lat() - dLat);
            double n = Math.min(90, a.lat() + dLat);
            double w = a.lng() - dLng;
            double e = a.lng() + dLng;
            if (dLng >= 180) {
                out.add(new Box(s, -180, n, 180));
            } else if (w < -180) {
                out.add(new Box(s, w + 360, n, 180));
                out.add(new Box(s, -180, n, e));
            } else if (e > 180) {
                out.add(new Box(s, w, n, 180));
                out.add(new Box(s, -180, n, e - 360));
            } else {
                out.add(new Box(s, w, n, e));
            }
        }
        return out;
    }

    static boolean validMmsi(String mmsi) {
        return mmsi != null && mmsi.matches("\\d{9}") && !mmsi.equals("000000000");
    }

    /** 速度：102.3 节表示不可用，超过 102.2 视为不可用。 */
    static Double speed(Double sog) {
        return sog == null || sog < 0 || sog >= 102.25 ? null : sog;
    }

    /** 航向：优先船首向（511 不可用），其次对地航向（360 不可用）。 */
    public static Double heading(Double trueHeading, Double cog) {
        if (trueHeading != null && trueHeading >= 0 && trueHeading < 360) {
            return trueHeading;
        }
        if (cog != null && cog >= 0 && cog < 360) {
            return cog;
        }
        return null;
    }

    /** 坐标：纬度 91、经度 181 表示不可用。 */
    static boolean validPosition(double lat, double lng) {
        return lat >= -90 && lat <= 90 && lng >= -180 && lng <= 180 && !(lat == 0 && lng == 0);
    }

    /** 船名、呼号：去掉 AIS 6 位字符集的填充符 '@' 和空白。 */
    static String clean(String s) {
        if (s == null) {
            return null;
        }
        String t = s.replace('@', ' ').strip().replaceAll("\\s+", " ");
        return t.isEmpty() ? null : t.toUpperCase(Locale.ROOT);
    }

    static Normalized.TrackPoint point(String mmsi, Instant ts, double lat, double lng, Double sog, Double heading, String name,
                                       Integer accuracy, String sourceId) {
        return new Normalized.TrackPoint(mmsi, KIND, ts, lat, lng, null, speed(sog), heading, clean(name), null, accuracy, "ais",
                sourceId);
    }
}
