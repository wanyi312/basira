package com.basira.biz.track;

import com.basira.sdk.core.text.MatchKeys;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 航迹与实体的对应（doc/航迹参与交叉印证设计.md 3.4）。
 * <ul>
 *   <li>强对应：船舶 MMSI；航空器 ICAO24（统一小写）；占位地址（000001 等）要地址加呼号，航迹键与采集端一致（地址 + 小写呼号）。</li>
 *   <li>弱对应：只有呼号相同。同一呼号会被不同的飞机使用，只在时间接近时才算，身份维度按名称级打分。</li>
 * </ul>
 */
public class TrackLinks {

    public static final String STRONG = "strong";
    public static final String WEAK = "weak";

    private static final Pattern HEX6 = Pattern.compile("[0-9a-fA-F]{6}");
    private static final Pattern MMSI = Pattern.compile("\\d{9}");
    private static final Pattern COMPOSITE = Pattern.compile("([0-9a-f]{6})([a-z][a-z0-9]{1,7})");
    private static final Pattern CALLSIGN = Pattern.compile("[A-Z][A-Z0-9]{1,7}");
    static final int MAX_WEAK = 5;

    private final JdbcTemplate jdbc;

    public TrackLinks(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 一个对应：航迹键、类型（AIR / VESSEL）、强弱、依据（mmsi、icao24、icao24+callsign、callsign）。 */
    public record Link(String trackKey, String kind, String strength, String via) {
    }

    /** 实体识别码对应的航迹（强对应），没有时为 null。 */
    public static Link strongOf(Map<String, ?> identifiers) {
        if (identifiers == null) {
            return null;
        }
        if (identifiers.get("mmsi") instanceof String m && MMSI.matcher(m.strip()).matches()) {
            return new Link(m.strip(), "VESSEL", STRONG, "mmsi");
        }
        if (identifiers.get("icao24") instanceof String h && HEX6.matcher(h.strip()).matches()) {
            String hex = h.strip().toLowerCase(Locale.ROOT);
            if (!placeholder(hex)) {
                return new Link(hex, "AIR", STRONG, "icao24");
            }
            String cs = callsign(identifiers.get("callsign"));
            return cs == null ? null : new Link(hex + cs.toLowerCase(Locale.ROOT), "AIR", STRONG, "icao24+callsign");
        }
        return null;
    }

    /** 实体有能对应航迹的识别码（MMSI、ICAO24 或呼号）：情报说的是一个确定的平台。 */
    public static boolean identified(Map<String, ?> identifiers) {
        return strongOf(identifiers) != null || identifiers != null && callsign(identifiers.get("callsign")) != null;
    }

    /**
     * 实体对应的航迹：强对应一条；没有强对应、只有呼号时，按呼号找时间窗内出现过的航迹（弱对应，最多 5 条）。
     * 呼号取最新值（biz_track_last），呼号在之后变过的航迹会漏掉，弱对应本来就只作参考。
     */
    public List<Link> forEntity(Map<String, ?> identifiers, Instant from, Instant to) {
        Link strong = strongOf(identifiers);
        if (strong != null) {
            return List.of(strong);
        }
        String cs = identifiers == null ? null : callsign(identifiers.get("callsign"));
        if (cs == null) {
            return List.of();
        }
        List<Link> out = new ArrayList<>();
        jdbc.queryForList("""
                SELECT track_key FROM biz_track_last WHERE upper(callsign) = ? AND ts >= ? AND coalesce(callsign_at, ts) <= ?
                ORDER BY ts DESC LIMIT ?""", String.class, cs, com.basira.biz.support.Sql.ts(from), com.basira.biz.support.Sql.ts(to),
                MAX_WEAK).forEach(k -> out.add(new Link(k, "AIR", WEAK, "callsign")));
        return out;
    }

    /**
     * 用航迹找实体时要查的匹配键：船舶 MMSI；航空器 ICAO24（占位地址不查地址，改查呼号，再用 {@link #strength} 核对地址）；
     * 有呼号时加呼号键（弱对应）。
     */
    public static List<String> resolveKeys(String trackKey, String kind, String callsign) {
        List<String> keys = new ArrayList<>();
        if (trackKey == null) {
            return keys;
        }
        String k = trackKey.strip().toLowerCase(Locale.ROOT);
        if ("VESSEL".equals(kind)) {
            if (MMSI.matcher(k).matches()) {
                keys.add(MatchKeys.identifierKey("mmsi", k));
            }
            return keys;
        }
        String cs = callsign(callsign);
        Matcher c = COMPOSITE.matcher(k);
        if (HEX6.matcher(k).matches() && !placeholder(k)) {
            keys.add(MatchKeys.identifierKey("icao24", k));
        } else if (c.matches() && cs == null) {
            cs = callsign(c.group(2));
        }
        if (cs != null) {
            keys.add(MatchKeys.identifierKey("callsign", cs));
        }
        return keys;
    }

    /** 航迹与一个实体的对应强弱，对不上时为 null。 */
    public static String strength(String trackKey, String kind, String callsign, Map<String, ?> identifiers) {
        if (trackKey == null || identifiers == null) {
            return null;
        }
        Link strong = strongOf(identifiers);
        if (strong != null && strong.kind().equals(kind) && strong.trackKey().equals(trackKey.strip().toLowerCase(Locale.ROOT))) {
            return STRONG;
        }
        if (!"AIR".equals(kind)) {
            return null;
        }
        String cs = callsign(callsign);
        Matcher c = COMPOSITE.matcher(trackKey.strip().toLowerCase(Locale.ROOT));
        if (cs == null && c.matches()) {
            cs = callsign(c.group(2));
        }
        String ecs = callsign(identifiers.get("callsign"));
        return cs != null && cs.equals(ecs) ? WEAK : null;
    }

    /** 占位地址：000000–00000f、ffffff（与采集端 AdsbAdapter 一致）。 */
    static boolean placeholder(String hex) {
        int v = Integer.parseInt(hex, 16);
        return v <= 0xf || v == 0xffffff;
    }

    /** 可信呼号：字母开头、2–8 位字母数字、不是同一个字符重复；归一化为大写去空白。 */
    static String callsign(Object v) {
        if (!(v instanceof String s)) {
            return null;
        }
        String c = s.replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
        return CALLSIGN.matcher(c).matches() && c.chars().distinct().count() > 1 ? c : null;
    }
}
