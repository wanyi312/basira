package com.basira.biz.track;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 航迹身份核对（doc/身份不符航迹规则设计.md）：注册国、运营国、呼号变化、无效地址。
 * 对照表在 {@code track/identity.json}，查不到的一律视为未知，不判为不符。
 */
public final class TrackIdentity {

    /** 同一航迹的两个有效呼号相隔不超过此时长才比较（更久以前的呼号视为上一个航班）。 */
    public static final Duration CALLSIGN_WINDOW = Duration.ofMinutes(30);
    /** 飞机低于此高度时不判断呼号变化（落地后换下一个航班）。 */
    public static final int CALLSIGN_MIN_ALT_FT = 1000;

    private static final Pattern VALID = Pattern.compile("[A-Z0-9]{2,8}");
    private static final Pattern ICAO_FLIGHT = Pattern.compile("([A-Z]{3})(\\d[0-9A-Z]{0,4})");
    private static final Pattern IATA_FLIGHT = Pattern.compile("([A-Z0-9]{2})(\\d{1,4}[A-Z]?)");
    private static final Pattern HEX6 = Pattern.compile("[0-9a-f]{6}");
    private static final Pattern MMSI = Pattern.compile("\\d{9}");

    private record Block(int from, int to, String country) {
    }

    private static final List<Block> BLOCKS = new ArrayList<>();
    private static final Map<String, String> AIRLINES = new HashMap<>();
    private static final Set<String> PLACEHOLDERS = new HashSet<>();

    static {
        try (InputStream in = TrackIdentity.class.getResourceAsStream("/track/identity.json")) {
            JsonNode d = new ObjectMapper().readTree(in);
            d.path("icao24_blocks").forEach(b -> BLOCKS.add(new Block(Integer.parseInt(b.get(0).asText(), 16),
                    Integer.parseInt(b.get(1).asText(), 16), b.get(2).asText())));
            d.path("airlines").fields().forEachRemaining(e -> AIRLINES.put(e.getKey(), e.getValue().asText()));
            d.path("callsign_placeholders").forEach(x -> PLACEHOLDERS.add(x.asText()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private TrackIdentity() {
    }

    /** 飞机呼号（同 {@link #callsign(String, String, String)}，按飞机处理）。 */
    public static String callsign(String raw, String trackKey) {
        return callsign("AIR", raw, trackKey);
    }

    /**
     * 有效呼号：飞机去掉空白、转为大写，2–8 位字母数字；船舶为船名（AIS 最长 20 个字符，含空格），
     * 转为大写、只留字母数字和空格并合并空格。占位值、地址本身、重复字符时返回 null。
     */
    public static String callsign(String kind, String raw, String trackKey) {
        if (raw == null) {
            return null;
        }
        String cs;
        if ("VESSEL".equals(kind)) {
            cs = raw.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9 ]", " ").replaceAll(" +", " ").strip();
            if (cs.length() < 2 || cs.length() > 32) {
                return null;
            }
        } else {
            cs = raw.replaceAll("\\s", "").toUpperCase(Locale.ROOT);
            if (!VALID.matcher(cs).matches()) {
                return null;
            }
        }
        if (PLACEHOLDERS.contains(cs) || cs.replace(" ", "").chars().distinct().count() <= 1
                || (trackKey != null && cs.equalsIgnoreCase(trackKey))) {
            return null;
        }
        return cs;
    }

    /** 注册国：飞机按 24 位地址所在的 ICAO 分配段；船舶暂不判断。 */
    public static String regCountry(String kind, String trackKey) {
        if (!"AIR".equals(kind) || trackKey == null || !HEX6.matcher(trackKey.toLowerCase(Locale.ROOT)).matches()) {
            return null;
        }
        int v = Integer.parseInt(trackKey, 16);
        for (Block b : BLOCKS) {
            if (v >= b.from() && v <= b.to()) {
                return b.country();
            }
        }
        return null;
    }

    /** 运营国：呼号为 ICAO 航空公司代码 + 航班号时按代码查表。 */
    public static String operatorCountry(String kind, String cs) {
        if (!"AIR".equals(kind) || cs == null) {
            return null;
        }
        Matcher m = ICAO_FLIGHT.matcher(cs);
        return m.matches() ? AIRLINES.get(m.group(1)) : null;
    }

    /** 航班号（去掉航空公司代码）；拆不出来时为 null。 */
    static String flightNumber(String cs) {
        Matcher m = ICAO_FLIGHT.matcher(cs);
        if (m.matches()) {
            return m.group(2);
        }
        m = IATA_FLIGHT.matcher(cs);
        return m.matches() ? m.group(2) : null;
    }

    /** 两个呼号是否算“变化”：不同，且不是同一航班号的不同写法。 */
    static boolean differentFlight(String kind, String a, String b) {
        if (a.equals(b)) {
            return false;
        }
        if (!"AIR".equals(kind)) {
            // 船名只比字母数字：各来源的空格写法不同（“ERVIK IV”与“ERVIKIV”是同一艘船）
            return !a.replace(" ", "").equals(b.replace(" ", ""));
        }
        String fa = flightNumber(a);
        return fa == null || !fa.equals(flightNumber(b));
    }

    /** 地址无效：飞机不是 6 位十六进制、处于未分配段或为 FFFFFF；船舶不是船舶电台的 MMSI。 */
    public static boolean addressInvalid(String kind, String trackKey) {
        if (trackKey == null) {
            return false;
        }
        String k = trackKey.toLowerCase(Locale.ROOT);
        if (k.startsWith("~")) {
            return false; // 聚合服务给非 ICAO 地址（TIS-B 等）加的前缀：不是伪造
        }
        if ("AIR".equals(kind)) {
            if (!HEX6.matcher(k).matches()) {
                return true;
            }
            int v = Integer.parseInt(k, 16);
            return v < 0x004000 || v == 0xFFFFFF;
        }
        if ("VESSEL".equals(kind)) {
            if (!MMSI.matcher(k).matches()) {
                return true;
            }
            char first = k.charAt(0);
            return first < '2' || first > '7' || k.chars().distinct().count() == 1 || k.equals("123456789");
        }
        return false;
    }

    /** 上一个有效呼号及其最后出现时间。 */
    public record LastCallsign(String callsign, Instant at) {
    }

    /**
     * 把身份事实写入 facts，并返回更新后的上一个有效呼号。
     * @param last 同一航迹上一个有效呼号（可为 null）
     */
    public static LastCallsign apply(Map<String, Object> facts, String kind, String trackKey, String rawCallsign,
                                     Integer altitudeFt, Instant ts, LastCallsign last) {
        String cs = callsign(kind, rawCallsign, trackKey);
        String reg = regCountry(kind, trackKey);
        String op = operatorCountry(kind, cs);
        boolean countryMismatch = reg != null && op != null && !reg.equals(op);
        boolean changed = cs != null && last != null && last.callsign() != null
                && !ts.isBefore(last.at()) && Duration.between(last.at(), ts).compareTo(CALLSIGN_WINDOW) <= 0
                && differentFlight(kind, last.callsign(), cs)
                && (!"AIR".equals(kind) || (altitudeFt != null && altitudeFt > CALLSIGN_MIN_ALT_FT));
        boolean invalid = addressInvalid(kind, trackKey);
        facts.put("reg_country", reg);
        facts.put("operator_country", op);
        facts.put("country_mismatch", countryMismatch);
        facts.put("callsign_changed", changed);
        facts.put("address_invalid", invalid);
        facts.put("identity_mismatch", countryMismatch || changed || invalid);
        if (changed) {
            facts.put("prev_callsign", last.callsign());
        }
        return cs == null ? last : new LastCallsign(cs, ts);
    }

    /** 告警证据中的身份部分；没有任何身份问题时返回 null。 */
    public static Map<String, Object> evidence(Map<String, Object> facts) {
        if (!Boolean.TRUE.equals(facts.get("identity_mismatch"))) {
            return null;
        }
        List<String> reasons = new ArrayList<>();
        for (String k : List.of("callsign_changed", "address_invalid", "country_mismatch")) {
            if (Boolean.TRUE.equals(facts.get(k))) {
                reasons.add(k);
            }
        }
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("reasons", reasons);
        if (facts.get("prev_callsign") != null) {
            m.put("prev_callsign", facts.get("prev_callsign"));
        }
        if (facts.get("reg_country") != null) {
            m.put("reg_country", facts.get("reg_country"));
        }
        if (facts.get("operator_country") != null) {
            m.put("operator_country", facts.get("operator_country"));
        }
        return m;
    }
}
