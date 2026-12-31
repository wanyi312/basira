package com.basira.data.geo;

import com.basira.data.support.Sql;
import com.basira.sdk.core.text.MatchKeys;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 离线地名库（doc/航迹参与交叉印证设计.md 3.1、10.1）：GeoNames（CC BY 4.0）加 OurAirports（公有领域）的关注区域部分。
 * 镜像内打包，启动时版本不同则整表替换；运行时不联网。按实体的名称匹配键（与 match_keys 相同的 n: 键）给出候选。
 */
public class Gazetteer {

    private static final Logger log = LoggerFactory.getLogger(Gazetteer.class);
    static final String RESOURCE = "gazetteer/gazetteer.tsv.gz";
    static final String GLOBAL_RESOURCE = "gazetteer/gazetteer-global.tsv.gz";
    /** 区域外同名城市的人口达到这个值、且不少于候选人口的一半时，候选不自动采用。 */
    static final long GLOBAL_CITY_POPULATION = 100_000;
    /** 名称归一后少于 3 个字符的不参与匹配（如 "Al"、"Ras"），避免大量误配。 */
    static final int MIN_KEY_CHARS = 3;
    /** 候选都在这个距离内时视为同一个地方（城市和同名行政区、GeoNames 与 OurAirports 的同一机场）。 */
    static final double SAME_PLACE_KM = 30;
    public static final int MAX_CANDIDATES = 20;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private volatile String version;

    public Gazetteer(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
    }

    /** 地名库的一条记录。 */
    public record Place(String id, String name, List<String> altNames, String feature, String country, double lat, double lng,
                        long population, List<String> codes, double precisionKm, boolean primaryHit, List<String> matched) {

        Place(String id, String name, List<String> altNames, String feature, String country, double lat, double lng, long population,
              List<String> codes, double precisionKm, boolean primaryHit) {
            this(id, name, altNames, feature, country, lat, lng, population, codes, precisionKm, primaryHit, List.of());
        }

        public Map<String, Object> view() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("name", name);
            m.put("alt_names", altNames.size() > 8 ? altNames.subList(0, 8) : altNames);
            m.put("feature", feature);
            m.put("country", country);
            m.put("lat", lat);
            m.put("lng", lng);
            m.put("population", population);
            m.put("codes", codes);
            m.put("precision_km", precisionKm);
            m.put("primary_hit", primaryHit);
            return m;
        }
    }

    /** 当前地名库版本（资源文件摘要的前 16 位）；没有资源文件时为 null。 */
    public String version() {
        if (version == null) {
            version = jdbc.query("SELECT version FROM geo_gazetteer_meta WHERE id = 1", (rs, i) -> rs.getString(1)).stream().findFirst()
                    .orElse(null);
        }
        return version;
    }

    public Map<String, Object> info() {
        Map<String, Object> m = new LinkedHashMap<>();
        jdbc.query("SELECT version, row_count, loaded_at FROM geo_gazetteer_meta WHERE id = 1", rs -> {
            m.put("version", rs.getString(1));
            m.put("rows", rs.getInt(2));
            m.put("loaded_at", Sql.iso(rs, "loaded_at"));
        });
        m.put("sources", List.of(
                Map.of("name", "GeoNames", "url", "https://www.geonames.org/", "license", "CC BY 4.0",
                        "license_url", "https://creativecommons.org/licenses/by/4.0/"),
                Map.of("name", "OurAirports", "url", "https://ourairports.com/data/", "license", "Public Domain")));
        return m;
    }

    /** 导入镜像内的地名库（版本相同则跳过）。返回导入的条数，跳过时为 -1。 */
    public int load() {
        ClassPathResource res = new ClassPathResource(RESOURCE);
        if (!res.exists()) {
            log.warn("Gazetteer resource {} not found", RESOURCE);
            return -1;
        }
        byte[] data;
        byte[] global;
        try (InputStream in = res.getInputStream()) {
            data = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read gazetteer", e);
        }
        ClassPathResource gres = new ClassPathResource(GLOBAL_RESOURCE);
        try (InputStream in = gres.exists() ? gres.getInputStream() : InputStream.nullInputStream()) {
            global = in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read gazetteer", e);
        }
        byte[] both = java.util.Arrays.copyOf(data, data.length + global.length);
        System.arraycopy(global, 0, both, data.length, global.length);
        String v = digest(both);
        if (v.equals(jdbc.query("SELECT version FROM geo_gazetteer_meta WHERE id = 1", (rs, i) -> rs.getString(1)).stream().findFirst()
                .orElse(null))) {
            version = v;
            return -1;
        }
        List<Place> places = parse(data);
        Integer n = tx.execute(s -> {
            jdbc.update("TRUNCATE geo_gazetteer, geo_gazetteer_key");
            List<Object[]> rows = new ArrayList<>();
            List<Object[]> keys = new ArrayList<>();
            for (Place p : places) {
                rows.add(new Object[] {p.id(), p.name(), Sql.array(p.altNames()), p.feature(), p.country(), p.lat(), p.lng(), p.population(),
                        Sql.array(p.codes()), p.precisionKm()});
                keys(p).forEach((k, primary) -> keys.add(new Object[] {k, p.id(), primary}));
                if (rows.size() >= 2000) {
                    flush(rows, keys);
                }
            }
            flush(rows, keys);
            jdbc.update("TRUNCATE geo_gazetteer_global");
            Map<String, Object[]> g = new LinkedHashMap<>();
            if (global.length > 0) {
                for (String[] c : lines(global)) {
                    String k = c.length < 3 ? null : MatchKeys.nameKey(c[0]);
                    if (k == null || !("city".equals(c[2]) || "country".equals(c[2]))) {
                        continue;
                    }
                    long pop;
                    try {
                        pop = Long.parseLong(c[1]);
                    } catch (NumberFormatException e) {
                        continue;
                    }
                    g.merge(k + "\t" + c[2], new Object[] {k, c[2], pop}, (a, b) -> (long) a[2] >= (long) b[2] ? a : b);
                }
                jdbc.batchUpdate("INSERT INTO geo_gazetteer_global (key, kind, population) VALUES (?, ?, ?)", new ArrayList<>(g.values()));
            }
            jdbc.update("""
                    INSERT INTO geo_gazetteer_meta (id, version, row_count, loaded_at) VALUES (1, ?, ?, ?)
                    ON CONFLICT (id) DO UPDATE SET version = EXCLUDED.version, row_count = EXCLUDED.row_count, loaded_at = EXCLUDED.loaded_at""",
                    v, places.size(), Sql.ts(clock.instant()));
            return places.size();
        });
        version = v;
        log.info("Gazetteer {} loaded: {} places", v, n);
        return n == null ? 0 : n;
    }

    private void flush(List<Object[]> rows, List<Object[]> keys) {
        if (!rows.isEmpty()) {
            jdbc.batchUpdate("""
                    INSERT INTO geo_gazetteer (id, name, alt_names, feature, country, lat, lng, population, codes, precision_km)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", rows);
            rows.clear();
        }
        if (!keys.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO geo_gazetteer_key (key, gaz_id, primary_name) VALUES (?, ?, ?) ON CONFLICT DO NOTHING", keys);
            keys.clear();
        }
    }

    /** 一条记录的匹配键：名称、别名、代码（键 → 是否主名称或代码）。 */
    static Map<String, Boolean> keys(Place p) {
        Map<String, Boolean> out = new LinkedHashMap<>();
        add(out, p.name(), true);
        for (String c : p.codes()) {
            int i = c.indexOf(':');
            add(out, i < 0 ? c : c.substring(i + 1), true);
        }
        p.altNames().forEach(a -> add(out, a, false));
        return out;
    }

    private static void add(Map<String, Boolean> out, String name, boolean primary) {
        String k = MatchKeys.nameKey(name);
        if (k != null && k.length() - 2 >= MIN_KEY_CHARS) {
            out.merge(k, primary, Boolean::logicalOr);
        }
    }

    private static List<String[]> lines(byte[] gz) {
        List<String[]> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new GZIPInputStream(new java.io.ByteArrayInputStream(gz)),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                out.add(line.split("\t", -1));
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot parse gazetteer", e);
        }
        return out;
    }

    static List<Place> parse(byte[] gz) {
        List<Place> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new GZIPInputStream(new java.io.ByteArrayInputStream(gz)),
                StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] c = line.split("\t", -1);
                if (c.length < 10) {
                    continue;
                }
                try {
                    out.add(new Place(c[0], c[1], split(c[2]), c[3], c[4].isEmpty() ? null : c[4], Double.parseDouble(c[5]),
                            Double.parseDouble(c[6]), Long.parseLong(c[7]), split(c[8]), Double.parseDouble(c[9]), false));
                } catch (NumberFormatException e) {
                    // 跳过格式不对的行
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot parse gazetteer", e);
        }
        return out;
    }

    private static List<String> split(String s) {
        return s.isEmpty() ? List.of() : Arrays.asList(s.split("\\|"));
    }

    /** 按文字查（地点名称、别名、ICAO/IATA 代码），用于人工选择。 */
    public List<Place> search(String q, int limit) {
        String k = MatchKeys.nameKey(q);
        if (k == null) {
            return List.of();
        }
        return jdbc.query("""
                SELECT g.*, bool_or(k.primary_name) AS primary_hit FROM geo_gazetteer g JOIN geo_gazetteer_key k ON k.gaz_id = g.id
                WHERE k.key = ? OR (length(?) >= 6 AND k.key LIKE ? ESCAPE '\\')
                GROUP BY g.id ORDER BY bool_or(k.key = ?) DESC, bool_or(k.primary_name) DESC, g.population DESC, g.id LIMIT ?""",
                (rs, i) -> place(rs), k, k, Sql.likeEscape(k) + "%", k, Math.max(1, Math.min(limit, 50)));
    }

    /** 名称匹配键对应的候选（主名称、代码命中的排在前）。 */
    public List<Place> candidates(Collection<String> matchKeys) {
        List<String> keys = matchKeys.stream().filter(k -> k.startsWith("n:") && k.length() - 2 >= MIN_KEY_CHARS).distinct().toList();
        if (keys.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT g.*, bool_or(k.primary_name) AS primary_hit, array_agg(k.key) AS matched
                FROM geo_gazetteer g JOIN geo_gazetteer_key k ON k.gaz_id = g.id
                WHERE k.key = ANY(?) GROUP BY g.id ORDER BY bool_or(k.primary_name) DESC, g.population DESC, g.id LIMIT ?""",
                (rs, i) -> place(rs), Sql.array(keys), MAX_CANDIDATES + 1);
    }

    /**
     * 自动采用的选择：全部候选都在 {@link #SAME_PLACE_KM} 以内（同一个地方的不同记录）时，取精度最细的一条
     * （同精度取人口多的）。设施类实体只看设施类候选（S 类），没有时不自动采用；其他地点先排除设施类候选
     * （城市"阿巴斯港"不能取到同名机场的坐标），排除后为空才看设施类；有城镇时再排除同名一级行政区。
     * 最后还要通过 {@link #trusted}。其余情况返回 null，留给人确认。
     */
    public static Place pick(List<Place> candidates, boolean facility) {
        return pick(candidates, facility, Map.of());
    }

    public static Place pick(List<Place> candidates, boolean facility, Map<String, Global> globals) {
        List<Place> c = facility ? candidates.stream().filter(p -> p.feature().startsWith("S.")).toList()
                : candidates.stream().filter(p -> !p.feature().startsWith("S.")).toList();
        if (!facility && c.isEmpty()) {
            c = candidates;
        }
        // 有同名城镇时只看城镇（基辅与基辅州、阿布扎比城与阿布扎比岛）：情报里多指城镇。人工岛（迪拜"世界岛"以国家、地区命名）不自动采用
        if (c.stream().anyMatch(p -> p.feature().startsWith("P."))) {
            c = c.stream().filter(p -> p.feature().startsWith("P.")).toList();
        }
        c = c.stream().filter(p -> !"T.ISLF".equals(p.feature())).toList();
        if (c.isEmpty()) {
            return null;
        }
        if (c.isEmpty() || c.size() > MAX_CANDIDATES) {
            return null;
        }
        for (Place a : c) {
            for (Place b : c) {
                if (km(a.lat(), a.lng(), b.lat(), b.lng()) > SAME_PLACE_KM) {
                    return null;
                }
            }
        }
        Place best = c.stream().min((a, b) -> a.precisionKm() != b.precisionKm() ? Double.compare(a.precisionKm(), b.precisionKm())
                : Long.compare(b.population(), a.population())).orElse(null);
        return best != null && trusted(best) && !sharedWithElsewhere(best, globals) ? best : null;
    }

    /**
     * 只按别名命中的小地方不自动采用：别名里常有别处大地方的旧称、转写（德黑兰不在关注区域内，别名命中的是小城 Tīrān）。
     * 主名称或代码命中的、或人口 ≥ 10 万的城镇、水域、岛屿、一级行政区可以自动采用。
     */
    static boolean trusted(Place p) {
        if (p.primaryHit()) {
            return true;
        }
        return p.feature().startsWith("P.") ? p.population() >= 100_000 : !p.feature().startsWith("S.");
    }

    /**
     * 与区域外的地方同名：与某个国家同名（同名首都除外，如吉布提），或区域外有同名大城市（≥ 10 万人且不少于候选人口的一半，
     * 如 Kabul、Lima、Philadelphia；亚历山大港远大于美国的同名城市，不受影响）。
     */
    static boolean sharedWithElsewhere(Place p, Map<String, Global> globals) {
        for (String k : p.matched()) {
            Global g = globals.get(k);
            if (g == null) {
                continue;
            }
            if (g.country() && !"P.PPLC".equals(p.feature())) {
                return true;
            }
            if (g.cityPopulation() >= GLOBAL_CITY_POPULATION && g.cityPopulation() * 2 >= p.population()) {
                return true;
            }
        }
        return false;
    }

    public Place get(String id) {
        return jdbc.query("SELECT *, true AS primary_hit FROM geo_gazetteer WHERE id = ?", (rs, i) -> place(rs), id).stream().findFirst().orElse(null);
    }

    private static Place place(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Place(rs.getString("id"), rs.getString("name"), Sql.strings(rs, "alt_names"), rs.getString("feature"),
                rs.getString("country"), rs.getDouble("lat"), rs.getDouble("lng"), rs.getLong("population"), Sql.strings(rs, "codes"),
                rs.getDouble("precision_km"), rs.getBoolean("primary_hit"), hasColumn(rs, "matched") ? Sql.strings(rs, "matched") : List.of());
    }

    private static boolean hasColumn(java.sql.ResultSet rs, String col) throws java.sql.SQLException {
        java.sql.ResultSetMetaData md = rs.getMetaData();
        for (int i = 1; i <= md.getColumnCount(); i++) {
            if (col.equalsIgnoreCase(md.getColumnLabel(i))) {
                return true;
            }
        }
        return false;
    }

    /** 区域外的同名：人口最多的同名城市、是否与某个国家同名。 */
    public record Global(long cityPopulation, boolean country) {
    }

    /** 候选命中的名称键在同名核对表中的记录。 */
    public Map<String, Global> globals(Collection<Place> candidates) {
        List<String> keys = candidates.stream().flatMap(p -> p.matched().stream()).distinct().toList();
        Map<String, Global> out = new LinkedHashMap<>();
        if (keys.isEmpty()) {
            return out;
        }
        jdbc.query("""
                SELECT key, coalesce(max(population) FILTER (WHERE kind = 'city'), 0) AS city, bool_or(kind = 'country') AS country
                FROM geo_gazetteer_global WHERE key = ANY(?) GROUP BY key""",
                rs -> {
                    out.put(rs.getString("key"), new Global(rs.getLong("city"), rs.getBoolean("country")));
                }, (Object) Sql.array(keys));
        return out;
    }

    static double km(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double h = Math.pow(Math.sin((p2 - p1) / 2), 2)
                + Math.cos(p1) * Math.cos(p2) * Math.pow(Math.sin(Math.toRadians(lng2 - lng1) / 2), 2);
        return 2 * 6371.0 * Math.asin(Math.sqrt(h));
    }

    private static String digest(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)).substring(0, 16);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
