package com.basira.source.adapter.ais;

import com.basira.source.adapter.AdapterMode;
import com.basira.source.adapter.Checkpoints;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.FetchResult;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.SourceContext;
import com.basira.source.adapter.adsb.AdsbAdapter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * 海上航迹备用来源：AISHub 数据接口（轮询，待确认清单第 58 项）。
 * <pre>
 * {"url": "https://data.aishub.net/ws.php"}   // 可选，默认值
 * </pre>
 * 用户名放在凭据引用中（AISHub 以 username 参数鉴权）。AISHub 限制每分钟 1 次请求，信源周期不应少于 60 秒。
 * 所有采集区域合并为一个包围盒查询（跨越 ±180° 经线时按区域分别查询），再只保留落在采集区域内的点；没有采集区域时拒绝采集。
 */
@Component
public class AisHubAdapter implements SourceAdapter {

    static final String DEFAULT_URL = "https://data.aishub.net/ws.php";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Override
    public String name() {
        return "aishub";
    }

    @Override
    public String type() {
        return "ais";
    }

    @Override
    public AdapterMode mode() {
        return AdapterMode.POLL;
    }

    @Override
    public List<String> validateConfig(JsonNode config) {
        String url = config.path("url").asText(DEFAULT_URL);
        return url.startsWith("https://") || url.startsWith("http://") ? List.of() : List.of("url");
    }

    @Override
    public FetchResult fetch(SourceContext ctx, Checkpoints checkpoint) throws Exception {
        String user = ctx.credential().filter(c -> !c.isBlank())
                .orElseThrow(() -> new IllegalStateException("AISHub username is not configured (credential_ref)"));
        List<Ais.Box> boxes = Ais.boxes(ctx.areas());
        if (boxes.isEmpty()) {
            throw new IllegalStateException("No collection area configured for this AIS source");
        }
        List<Ais.Box> queries = boxes.size() == ctx.areas().size() ? List.of(union(boxes)) : boxes;
        List<RawRecord> out = new ArrayList<>();
        for (Ais.Box b : queries) {
            String url = ctx.config().path("url").asText(DEFAULT_URL) + "?username=" + URLEncoder.encode(user.strip(), StandardCharsets.UTF_8)
                    + "&format=1&output=json&compress=0" + String.format(Locale.ROOT, "&latmin=%.4f&latmax=%.4f&lonmin=%.4f&lonmax=%.4f",
                    b.south(), b.north(), b.west(), b.east());
            EgressHttp.Response r = ctx.http().get(URI.create(url), Map.of("Accept", "application/json"));
            if (r.status() / 100 != 2) {
                throw new IllegalStateException("AISHub returned HTTP " + r.status());
            }
            JsonNode root = JSON.readTree(r.body());
            if (!root.isArray() || root.isEmpty()) {
                throw new IllegalStateException("Unexpected AISHub response");
            }
            JsonNode head = root.get(0);
            if (head.path("ERROR").asBoolean(false)) {
                String msg = head.path("ERROR_MESSAGE").asText("error");
                if (msg.toLowerCase(Locale.ROOT).contains("too frequent")) {
                    throw new EgressHttp.RateLimitedException(java.time.Duration.ofMinutes(1));
                }
                throw new IllegalStateException("AISHub error: " + msg);
            }
            if (root.size() > 1 && root.get(1).isArray()) {
                for (JsonNode v : root.get(1)) {
                    double lat = v.path("LATITUDE").asDouble(91);
                    double lng = v.path("LONGITUDE").asDouble(181);
                    if (ctx.areas().stream().anyMatch(a -> AdsbAdapter.within(a, lat, lng))) {
                        out.add(new RawRecord("-", v, ctx.clock().instant()));
                    }
                }
            }
        }
        return FetchResult.of(out, Map.of());
    }

    private static Ais.Box union(List<Ais.Box> boxes) {
        double s = 90, w = 180, n = -90, e = -180;
        for (Ais.Box b : boxes) {
            s = Math.min(s, b.south());
            w = Math.min(w, b.west());
            n = Math.max(n, b.north());
            e = Math.max(e, b.east());
        }
        return new Ais.Box(s, w, n, e);
    }

    @Override
    public List<Normalized> normalize(SourceContext ctx, RawRecord raw) {
        JsonNode v = raw.payload();
        String mmsi = v.path("MMSI").asText("");
        double lat = v.path("LATITUDE").asDouble(91);
        double lng = v.path("LONGITUDE").asDouble(181);
        if (!Ais.validMmsi(mmsi) || !Ais.validPosition(lat, lng)) {
            throw new IllegalArgumentException("invalid report");
        }
        Instant ts = time(v.path("TIME"), raw.fetchedAt());
        Double sog = v.has("SOG") ? v.path("SOG").asDouble() : null;
        Double hdg = Ais.heading(v.has("HEADING") ? v.path("HEADING").asDouble() : null, v.has("COG") ? v.path("COG").asDouble() : null);
        String name = v.path("NAME").asText(null);
        return List.of(Ais.point(mmsi, ts, lat, lng, sog, hdg, name, v.has("PAC") ? v.path("PAC").asInt() : null, ctx.sourceId()));
    }

    /** TIME：人类可读格式 "2026-12-16 08:30:02 GMT"，或 Unix 秒。 */
    static Instant time(JsonNode t, Instant fallback) {
        if (t.isNumber()) {
            return Instant.ofEpochSecond(t.asLong());
        }
        String s = t.asText("").replace(" GMT", "").replace(" UTC", "").strip();
        try {
            return s.isEmpty() ? fallback : LocalDateTime.parse(s, TIME).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    @Override
    public HealthProbe probe(SourceContext ctx) {
        long start = System.nanoTime();
        try {
            FetchResult r = fetch(ctx, new Checkpoints(Map.of()));
            return new HealthProbe(true, (System.nanoTime() - start) / 1_000_000, null, null, Map.of("records", r.records().size()));
        } catch (Exception e) {
            return new HealthProbe(false, (System.nanoTime() - start) / 1_000_000, null, e.getMessage(), Map.of());
        }
    }
}
