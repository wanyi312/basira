package com.basira.biz.track;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 航迹特征（doc/航迹参与交叉印证设计.md 3.3）：从航迹规则已经算出的逐点事实中识别可与“手法”对照的现象。
 * 特征与告警相互独立：特征只供交叉印证、研判使用，不产生告警。
 */
public final class TrackFeatures {

    private TrackFeatures() {
    }

    public static final List<String> ALL = List.of("emergency_squawk", "rapid_descent", "low_altitude", "callsign_change",
            "identity_mismatch", "placeholder_address", "transponder_gap", "loiter");

    static final Set<String> EMERGENCY_SQUAWKS = Set.of("7500", "7600", "7700");
    static final int DESCENT_MIN_ALT_FT = 8000;
    static final double DESCENT_FPM = -6000;
    /** 低空：高度不超过此值、且地速不低于 LOW_MIN_KT（排除地面滑行）。起降也会命中，交叉印证另有空间锚点约束。 */
    static final int LOW_ALT_FT = 3000;
    static final double LOW_MIN_KT = 100;
    /**
     * 信号中断：间隔 10 分钟到 3 小时，在 50 公里以外重新出现（原地停留后恢复不算）；航空器前后两点都在空中飞行
     * （高度 ≥ 5000 英尺），排除落地后再起飞、飞出采集范围几小时后又回来（2026-12-29 上线首日的误报来源）。
     */
    static final double GAP_MINUTES = 10;
    static final double GAP_MAX_MINUTES = 180;
    static final double GAP_KM = 50;
    static final int GAP_MIN_ALT_FT = 5000;
    /** 船舶绕圈要求航速不低于此值（锚泊时随水流打转，航向会来回变）。 */
    static final double VESSEL_LOITER_MIN_KT = 5;
    /** 绕圈：30 分钟内、离起点 50 公里以内，累计转向 ≥ 360°。 */
    static final Duration LOITER_WINDOW = Duration.ofMinutes(30);
    static final double LOITER_KM = 50;
    static final double LOITER_DEG = 360;

    /** 绕圈检测的状态（存于 biz_track_last）。 */
    public record Turn(double deg, Instant since, double lat, double lng) {
    }

    /** 一个点检测出的特征（特征 → 说明），以及更新后的绕圈状态。 */
    public record Detected(Map<String, Map<String, Object>> features, Turn turn) {
    }

    /**
     * @param facts 航迹规则对这个点算出的事实（含 climb_fpm、gap_minutes、身份事实）
     * @param prev  上一个点；跳点后为 null
     */
    public static Detected detect(String kind, TrackService.Point p, TrackService.Point prev, Map<String, Object> facts, Turn turn) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        boolean air = "AIR".equals(kind);
        if (air && p.squawk() != null && EMERGENCY_SQUAWKS.contains(p.squawk().strip())) {
            out.put("emergency_squawk", Map.of("squawk", p.squawk().strip()));
        }
        if (air && p.altitudeFt() != null && p.altitudeFt() > DESCENT_MIN_ALT_FT
                && facts.get("climb_fpm") instanceof Number c && c.doubleValue() < DESCENT_FPM) {
            out.put("rapid_descent", Map.of("climb_fpm", Math.round(c.doubleValue()), "altitude_ft", p.altitudeFt()));
        }
        if (air && p.altitudeFt() != null && p.altitudeFt() <= LOW_ALT_FT && p.speedKt() != null && p.speedKt() >= LOW_MIN_KT) {
            out.put("low_altitude", Map.of("altitude_ft", p.altitudeFt()));
        }
        if (Boolean.TRUE.equals(facts.get("callsign_changed"))) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("from", facts.get("prev_callsign"));
            d.put("to", p.callsign());
            out.put("callsign_change", d);
        }
        if (Boolean.TRUE.equals(facts.get("identity_mismatch"))) {
            out.put("identity_mismatch", Map.of());
        }
        if (air && Boolean.TRUE.equals(facts.get("address_invalid"))) {
            out.put("placeholder_address", Map.of());
        }
        // 只在入库的航迹（采集区域内，采样密）上判断：态势全球航迹只供规则判断、采样稀疏，十几分钟才出现一次很常见
        if (p.archive() && prev != null && facts.get("gap_minutes") instanceof Number g && g.doubleValue() >= GAP_MINUTES
                && g.doubleValue() <= GAP_MAX_MINUTES && (!air || (airborne(prev) && airborne(p)))) {
            double km = km(prev, p);
            if (km >= GAP_KM) {
                out.put("transponder_gap", Map.of("minutes", Math.round(g.doubleValue()), "km", Math.round(km)));
            }
        }
        boolean moving = air ? p.speedKt() == null || p.speedKt() >= LOW_MIN_KT
                : p.speedKt() != null && p.speedKt() >= VESSEL_LOITER_MIN_KT;
        Turn next = moving ? turn(p, prev, turn) : null;
        if (next != null && Math.abs(next.deg()) >= LOITER_DEG) {
            out.put("loiter", Map.of("turn_deg", Math.round(next.deg()), "center", List.of(round(next.lat()), round(next.lng()))));
        }
        return new Detected(out, next);
    }

    /** 累计转向：相邻两点的航向差（有符号）相加；超出时间窗或离起点太远时从当前点重新开始。 */
    static Turn turn(TrackService.Point p, TrackService.Point prev, Turn t) {
        if (p.headingDeg() == null) {
            return t;
        }
        if (prev == null || prev.headingDeg() == null || t == null || t.since() == null
                || Duration.between(t.since(), p.ts()).compareTo(LOITER_WINDOW) > 0
                || km(t.lat(), t.lng(), p.lat(), p.lng()) > LOITER_KM) {
            // 重新开始；已经满一圈的继续保持到窗口结束，避免绕圈中途被打断后立刻丢失
            return new Turn(0, p.ts(), p.lat(), p.lng());
        }
        double d = ((p.headingDeg() - prev.headingDeg() + 540) % 360) - 180;
        return new Turn(t.deg() + d, t.since(), t.lat(), t.lng());
    }

    private static boolean airborne(TrackService.Point p) {
        return p.altitudeFt() != null && p.altitudeFt() >= GAP_MIN_ALT_FT;
    }

    static double km(TrackService.Point a, TrackService.Point b) {
        return km(a.lat(), a.lng(), b.lat(), b.lng());
    }

    static double km(double lat1, double lng1, double lat2, double lng2) {
        return com.basira.biz.fusionsession.TrackSummary.haversine(new double[] {lat1, lng1}, new double[] {lat2, lng2});
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }
}
