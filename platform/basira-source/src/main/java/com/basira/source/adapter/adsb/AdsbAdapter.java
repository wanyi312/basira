package com.basira.source.adapter.adsb;

import com.basira.source.adapter.AdapterMode;
import com.basira.source.adapter.Checkpoints;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.FetchResult;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.SourceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 空中航迹（ADS-B）。按优先级依次尝试配置中的来源，前一个不可用时用下一个，健康详情中写明当前来源（《信源服务详细设计》第 8 章）：
 * <pre>
 * {"endpoints": [
 *   {"name": "opensky", "url": "http://basira-situation-feed:8000/api/live-data/fast?s={s}&w={w}&n={n}&e={e}", "format": "shadowbroker"},
 *   {"name": "adsb.lol", "url": "https://api.adsb.lol/v2/point/{lat}/{lon}/{radius_nm}", "format": "readsb"}]}
 * </pre>
 * 地址中含 {@code {lat}} 或 {@code {s}} 时按采集区域逐个查询（{@code {s}/{w}/{n}/{e}} 为区域的外接矩形，结果再按区域圆形范围筛选）；
 * 否则一次取全部，只保留落在采集区域内的点（没有采集区域时全部保留）。
 * <ul>
 *   <li>readsb 格式（adsb.lol、airplanes.live、adsb.fi）：{@code ac[]}，高度 {@code alt_baro} 英尺，速度 {@code gs} 节；</li>
 *   <li>shadowbroker 格式：{@code tracks[] / aircraft[] / flights[]}，或态势聚合服务 {@code /api/live-data/fast} 中的
 *       {@code commercial_flights / military_flights / private_flights / private_jets / tracked_flights}（合并，按 icao24 去重；
 *       聚合服务的航班来自 OpenSky，2026-12-25 起作为本系统航迹来源，不另占 OpenSky 配额），高度 {@code alt} 米，速度 {@code speed_knots} 节。</li>
 * </ul>
 * 态势全球航迹（2026-12-26）：配置 {@code "ships": true} 时同时取聚合服务数据中的船舶（{@code ships[]}，按 MMSI，
 * 不含公开资料推算的位置）；{@code "archive": false} 时航迹点只交给航迹规则判断、不写入数据服务。
 * 聚合服务的航班先按 {@link MilitaryClassifier} 识别军机（与态势地图一致），每个点带细分类别。
 */
@Component
public class AdsbAdapter implements SourceAdapter {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final double KM_PER_NM = 1.852;
    private static final double FT_PER_M = 3.28084;
    /** 聚合服务高度缺失时填 0（OpenSky 无气压高度、readsb 无 alt_baro）：高度 0 而地速超过此值的视为高度未知。 */
    static final double AIRBORNE_KT = 60;
    private static final double KM_PER_DEG = 111.32;
    /** 态势聚合服务数据中的航班列表。 */
    private static final List<String> FEED_FLIGHT_KEYS =
            List.of("commercial_flights", "military_flights", "private_flights", "private_jets", "tracked_flights");
    /** 聚合服务航班列表 → 细分类别。合并时军机优先于重点跟踪、民航（同一架飞机可能同时出现在几类中）。 */
    private static final Map<String, String> FEED_CATEGORY = Map.of("military_flights", "military", "tracked_flights", "tracked",
            "private_jets", "business_jet", "private_flights", "private", "commercial_flights", "commercial");
    private static final List<String> MERGE_ORDER =
            List.of("military_flights", "tracked_flights", "private_jets", "private_flights", "commercial_flights");

    /**
     * 每个信源每架飞机上次写入的位置。来源数据刷新比采集周期慢时（态势聚合服务约一分钟才更新一次 OpenSky 数据，采集 15 秒一次），
     * 同一位置会被反复取到；若每次都按取数时间写一个点，一分钟的高度变化会被压进 15 秒，下降率被放大数倍，误触发“高空急速下降”。
     * 位置（经纬度、高度）没有变化时不写点。只在归一化时判断（健康探测也会取数，但不归一化）。
     */
    private static final int LAST_SEEN_MAX = 50_000;
    private final Map<String, String> lastSeen = java.util.Collections.synchronizedMap(
            new LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > LAST_SEEN_MAX;
                }
            });

    @Override
    public String name() {
        return "adsb";
    }

    @Override
    public String type() {
        return "adsb";
    }

    @Override
    public AdapterMode mode() {
        return AdapterMode.POLL;
    }

    @Override
    public List<String> validateConfig(JsonNode config) {
        List<String> errors = new ArrayList<>();
        JsonNode eps = config.path("endpoints");
        if (!eps.isArray() || eps.isEmpty()) {
            errors.add("endpoints");
        }
        for (JsonNode e : eps) {
            String f = e.path("format").asText("");
            if (!f.equals("readsb") && !f.equals("shadowbroker")) {
                errors.add("endpoints.format");
            }
            if (e.path("url").asText("").isBlank() || e.path("name").asText("").isBlank()) {
                errors.add("endpoints.url");
            }
        }
        return errors;
    }

    @Override
    public FetchResult fetch(SourceContext ctx, Checkpoints checkpoint) throws Exception {
        List<String> failures = new ArrayList<>();
        Exception lastError = null;
        for (JsonNode ep : ctx.config().path("endpoints")) {
            String name = ep.path("name").asText();
            try {
                List<RawRecord> records = fetchEndpoint(ctx, ep);
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("active_endpoint", name);
                if (!failures.isEmpty()) {
                    detail.put("failed_endpoints", failures);
                }
                return new FetchResult(records, Map.of(), List.of(), detail);
            } catch (EgressHttp.EgressDeniedException e) {
                throw e; // 配置错误，不切换
            } catch (Exception e) {
                failures.add(name);
                lastError = e;
            }
        }
        throw lastError != null ? lastError : new IllegalStateException("No ADS-B endpoint configured");
    }

    private List<RawRecord> fetchEndpoint(SourceContext ctx, JsonNode ep) throws Exception {
        String url = ep.path("url").asText();
        String format = ep.path("format").asText();
        List<RawRecord> out = new ArrayList<>();
        if (url.contains("{lat}") || url.contains("{s}")) {
            if (ctx.areas().isEmpty()) {
                throw new IllegalStateException("Endpoint queries by area but no collection area is configured");
            }
            for (SourceContext.Area a : ctx.areas()) {
                int nm = (int) Math.min(250, Math.ceil(a.radiusKm() / KM_PER_NM));
                double dLat = a.radiusKm() / KM_PER_DEG;
                double dLng = a.radiusKm() / (KM_PER_DEG * Math.max(0.01, Math.cos(Math.toRadians(a.lat()))));
                String u = url.replace("{lat}", fmt(a.lat())).replace("{lon}", fmt(a.lng()))
                        .replace("{radius_nm}", String.valueOf(nm)).replace("{radius_km}", String.valueOf(a.radiusKm()))
                        .replace("{s}", fmt(Math.max(-90, a.lat() - dLat))).replace("{n}", fmt(Math.min(90, a.lat() + dLat)))
                        .replace("{w}", fmt(Math.max(-180, a.lng() - dLng))).replace("{e}", fmt(Math.min(180, a.lng() + dLng)));
                // 外接矩形查询要再按圆形范围筛选；按圆心半径查询的来源已经是圆形范围
                collect(ctx, request(ctx, u), format, a.id(), url.contains("{s}") ? List.of(a) : null, out);
            }
        } else {
            collect(ctx, request(ctx, url), format, "-", ctx.areas(), out);
        }
        return out;
    }

    private JsonNode request(SourceContext ctx, String url) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        ctx.credential().ifPresent(c -> headers.put("api-auth", c));
        EgressHttp.Response r = ctx.http().get(URI.create(url), headers);
        if (r.status() / 100 != 2) {
            throw new IllegalStateException("ADS-B endpoint returned HTTP " + r.status());
        }
        return JSON.readTree(r.body());
    }

    private void collect(SourceContext ctx, JsonNode root, String format, String scope, List<SourceContext.Area> filter,
                         List<RawRecord> out) {
        JsonNode list = root.isArray() ? root : first(root, "ac", "tracks", "aircraft", "flights", "states");
        if (list == null && "shadowbroker".equals(format) && FEED_FLIGHT_KEYS.stream().anyMatch(root::has)) {
            if (root instanceof ObjectNode o) {
                com.basira.source.situation.MilitaryClassifier.apply(o);
            }
            list = feedFlights(root);
            if (ctx.config().path("ships").asBoolean(false)) {
                list = withShips((com.fasterxml.jackson.databind.node.ArrayNode) list, root.path("ships"));
            }
        }
        if (list == null || !list.isArray()) {
            throw new IllegalStateException("Unexpected ADS-B response");
        }
        Instant at = root.has("now") && root.path("now").isNumber()
                ? Instant.ofEpochMilli(root.path("now").asLong() > 10_000_000_000L ? root.path("now").asLong()
                        : root.path("now").asLong() * 1000)
                : ctx.clock().instant();
        for (JsonNode ac : list) {
            if (filter != null && !filter.isEmpty()) {
                double lat = ac.path("lat").asDouble(Double.NaN);
                double lng = ac.has("lng") ? ac.path("lng").asDouble(Double.NaN) : ac.path("lon").asDouble(Double.NaN);
                if (filter.stream().noneMatch(a -> within(a, lat, lng))) {
                    continue;
                }
            }
            ObjectNode rec = ((ObjectNode) ac.deepCopy()).put("_format", format);
            out.add(new RawRecord(scope, rec, at));
        }
    }

    /**
     * 占位地址：没有分配给任何一架飞机的 ICAO24（000000 到 00000f、ffffff）。军机和政府飞机常用这类地址隐藏身份，
     * 同一时间可能有好几架飞机用同一个地址（2026-12-29 实例：000001 同时出现在迪拜和釜山），只按地址归并会把它们并成一条航迹。
     */
    static boolean placeholderAddress(String hex) {
        if (hex == null || !hex.matches("[0-9a-f]{6}")) {
            return false;
        }
        int v = Integer.parseInt(hex, 16);
        return v <= 0xf || v == 0xffffff;
    }

    /**
     * 可用来区分飞机的呼号：字母开头、2 到 8 位字母数字，且不是同一个字符重复。
     * 同一架飞机常在正常呼号和占位呼号之间来回换（2026-12-29 实例：000001 在 ZABEEL03、AAAAAAA、34373012 之间切换）。
     */
    static boolean credibleCallsign(String cs) {
        if (cs == null) {
            return false;
        }
        String c = cs.strip().toUpperCase(Locale.ROOT);
        return c.matches("[A-Z][A-Z0-9]{1,7}") && !c.matches("(.)\\1+");
    }

    /** 航迹键：ICAO24 地址（小写）；占位地址再接上可用的呼号（小写），呼号不可用时只用地址。 */
    static String trackKey(String hex, String callsign) {
        String h = hex.trim().toLowerCase(Locale.ROOT);
        if (!placeholderAddress(h) || !credibleCallsign(callsign)) {
            return h;
        }
        String cs = callsign.strip().toLowerCase(Locale.ROOT);
        return (h + cs).substring(0, Math.min(32, h.length() + cs.length()));
    }

    /** 占位地址下最近的各条航迹：地址 → (航迹键 → [纬度, 经度, 时间毫秒])。 */
    private final Map<String, Map<String, double[]>> placeholderTracks = new java.util.concurrent.ConcurrentHashMap<>();
    /** 归属占位呼号的点时，只看最近这么久内出现过的航迹。 */
    static final long PLACEHOLDER_RECENT_MS = 30 * 60_000L;
    /** 推算地速不超过此值（节）才算能飞到。 */
    static final double REACHABLE_KT = 1500;

    /**
     * 占位地址的点归到哪条航迹：呼号可用时为“地址 + 呼号”；呼号不可用（占位呼号、没有呼号）时，
     * 归到同一地址下最近出现、推算地速能飞到的那条（有几条时取最近的）；都不行时用地址本身。
     */
    String resolveKey(String hex, String callsign, double lat, double lng, Instant ts) {
        String h = hex.trim().toLowerCase(Locale.ROOT);
        if (!placeholderAddress(h)) {
            return h;
        }
        Map<String, double[]> recent = placeholderTracks.computeIfAbsent(h, k -> new java.util.concurrent.ConcurrentHashMap<>());
        long now = ts.toEpochMilli();
        recent.values().removeIf(v -> now - (long) v[2] > PLACEHOLDER_RECENT_MS);
        String key = trackKey(h, callsign);
        if (key.equals(h)) {
            double best = Double.MAX_VALUE;
            for (Map.Entry<String, double[]> e : recent.entrySet()) {
                double[] v = e.getValue();
                double km = km(v[0], v[1], lat, lng);
                double hours = Math.max(Math.abs(now - (long) v[2]), 1000) / 3_600_000.0;
                if (km / KM_PER_NM / hours <= REACHABLE_KT && km < best) {
                    best = km;
                    key = e.getKey();
                }
            }
        }
        if (recent.size() < 50 || recent.containsKey(key)) {
            recent.put(key, new double[] {lat, lng, now});
        }
        return key;
    }

    private static double km(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * 6371.0 * Math.asin(Math.min(1, Math.sqrt(h)));
    }

    /** 合并聚合服务的各类航班（同一架飞机可能同时在“军用”和“重点跟踪”中），按航迹键去重（占位地址按地址加呼号），记下细分类别。 */
    static JsonNode feedFlights(JsonNode root) {
        var merged = JSON.createArrayNode();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String k : MERGE_ORDER) {
            for (JsonNode f : root.path(k)) {
                String id = text(f, "icao24", "hex");
                String cs = text(f, "callsign", "flight");
                String hex = id == null ? null : id.trim().toLowerCase(Locale.ROOT);
                // 占位地址的飞机都保留（可能是几架飞机），按地址、呼号、位置区分重复
                String dedupe = hex != null && placeholderAddress(hex) ? hex + "|" + cs + "|" + f.path("lat").asText() + "," + f.path("lng").asText() : hex;
                if (id == null || seen.add(dedupe)) {
                    merged.add(f instanceof ObjectNode o ? o.deepCopy().put("_category", FEED_CATEGORY.get(k)) : f);
                }
            }
        }
        return merged;
    }

    /** 聚合服务数据中的船舶：有 MMSI 的（公开资料推算的位置 estimated 不算航迹）。 */
    static JsonNode withShips(com.fasterxml.jackson.databind.node.ArrayNode list, JsonNode ships) {
        for (JsonNode v : ships) {
            String mmsi = text(v, "mmsi");
            if (mmsi != null && !v.path("estimated").asBoolean(false) && v instanceof ObjectNode o) {
                list.add(o.deepCopy().put("_vessel", true));
            }
        }
        return list;
    }

    @Override
    public List<Normalized> normalize(SourceContext ctx, RawRecord raw) {
        JsonNode a = raw.payload();
        boolean archive = ctx.config().path("archive").asBoolean(true);
        if (a.path("_vessel").asBoolean(false)) {
            return vessel(ctx, raw, a, archive);
        }
        boolean sb = "shadowbroker".equals(a.path("_format").asText());
        String hex = text(a, "hex", "icao24");
        if (hex == null || !(a.path("lat").isNumber())) {
            throw new IllegalArgumentException("Aircraft without position or address");
        }
        double lat = a.path("lat").asDouble();
        double lng = a.has("lng") ? a.path("lng").asDouble() : a.path("lon").asDouble();
        Integer alt = null;
        if (sb && a.path("alt").isNumber()) {
            alt = (int) Math.round(a.path("alt").asDouble() * FT_PER_M);
        } else if (a.path("alt_baro").isNumber()) {
            alt = a.path("alt_baro").asInt();
        } else if ("ground".equals(a.path("alt_baro").asText())) {
            alt = 0;
        }
        Double speed = num(a, sb ? "speed_knots" : "gs");
        if (sb && alt != null && alt == 0 && speed != null && speed > AIRBORNE_KT) {
            alt = null;   // 聚合服务把缺失的高度填成 0：不能当作 0 英尺，否则低空规则误报
        }
        Double heading = sb ? num(a, "heading") : num(a, "track");
        Instant ts = raw.fetchedAt();
        if (a.path("seen_pos").isNumber()) {
            ts = ts.minusMillis((long) (a.path("seen_pos").asDouble() * 1000));
        }
        String position = lat + "," + lng + "," + alt;
        String callsign = text(a, "flight", "callsign");
        String trackKey = resolveKey(hex, callsign, lat, lng, ts);
        String key = ctx.sourceId() + "|" + trackKey;
        if (position.equals(lastSeen.put(key, position))) {
            return List.of();   // 位置没变（来源尚未刷新）
        }
        Integer nacp = a.path("nac_p").isNumber() ? Integer.valueOf(a.path("nac_p").asInt()) : null;
        return List.of(new Normalized.TrackPoint(trackKey, "AIR", ts, lat, lng, alt, speed,
                heading, callsign == null ? null : callsign.trim(), text(a, "squawk"), nacp, "adsb", ctx.sourceId(),
                text(a, "_category"), archive));
    }

    private List<Normalized> vessel(SourceContext ctx, RawRecord raw, JsonNode v, boolean archive) {
        String mmsi = text(v, "mmsi");
        if (mmsi == null || !v.path("lat").isNumber() || !v.path("lng").isNumber()) {
            throw new IllegalArgumentException("Vessel without position or MMSI");
        }
        double lat = v.path("lat").asDouble();
        double lng = v.path("lng").asDouble();
        String position = lat + "," + lng;
        if (position.equals(lastSeen.put(ctx.sourceId() + "|" + mmsi, position))) {
            return List.of();
        }
        Double sog = num(v, "sog");
        Double heading = com.basira.source.adapter.ais.Ais.heading(num(v, "heading"), num(v, "cog"));
        String name = text(v, "name");
        return List.of(new Normalized.TrackPoint(mmsi.trim(), com.basira.source.adapter.ais.Ais.KIND, raw.fetchedAt(), lat, lng,
                null, sog, heading, name == null ? null : name.trim(), null, null, "ais", ctx.sourceId(),
                text(v, "type"), archive));
    }

    @Override
    public HealthProbe probe(SourceContext ctx) {
        long start = System.nanoTime();
        try {
            FetchResult r = fetch(ctx, new Checkpoints(Map.of()));
            return new HealthProbe(true, (System.nanoTime() - start) / 1_000_000, null, null, r.detail());
        } catch (Exception e) {
            return new HealthProbe(false, (System.nanoTime() - start) / 1_000_000, null, e.getMessage(), Map.of());
        }
    }

    public static boolean within(SourceContext.Area a, double lat, double lng) {
        if (Double.isNaN(lat) || Double.isNaN(lng)) {
            return false;
        }
        double r = 6371.0;
        double dLat = Math.toRadians(lat - a.lat());
        double dLng = Math.toRadians(lng - a.lng());
        double h = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(a.lat())) * Math.cos(Math.toRadians(lat)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1, Math.sqrt(h))) <= a.radiusKm();
    }

    private static JsonNode first(JsonNode n, String... keys) {
        for (String k : keys) {
            if (n.has(k)) {
                return n.get(k);
            }
        }
        return null;
    }

    private static String text(JsonNode n, String... keys) {
        for (String k : keys) {
            if (n.hasNonNull(k) && !n.get(k).asText().isBlank()) {
                return n.get(k).asText();
            }
        }
        return null;
    }

    private static Double num(JsonNode n, String key) {
        return n.path(key).isNumber() ? n.path(key).asDouble() : null;
    }

    private static String fmt(double d) {
        return String.format(Locale.ROOT, "%.4f", d);
    }
}
