package com.basira.source.situation;

import com.basira.sdk.core.error.BasiraException;
import com.basira.source.config.SourceProperties;
import com.basira.source.domain.SourceErrors;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 态势总览地图的数据（《信源服务详细设计》第 13 章）：底图瓦片、地图字体、公开态势图层。浏览器只访问本服务，
 * 本服务再访问外部（瓦片、字体经出口代理）或集群内的态势聚合服务（Shadowbroker 后端）。
 * <ul>
 *   <li>态势图层所有用户共用一份缓存（按图层档和视野范围），聚合服务按来源地址限速，不能让每个浏览器各自去取；</li>
 *   <li>开启哪些图层由本服务按配置设定，浏览器只在已开启的图层中选择显示，不能改聚合服务的设置；</li>
 *   <li>瓦片、字体按字节数上限缓存在内存中（先进先淘汰）。</li>
 * </ul>
 */
public class SituationService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(SituationService.class);
    private static final Pattern FONTSTACK = Pattern.compile("[A-Za-z0-9 ,_-]{1,120}");
    private static final Pattern RANGE = Pattern.compile("(\\d{1,5})-(\\d{1,5})");
    private static final int MAX_LIVE_ENTRIES = 64;
    /** 聚合服务的单次响应上限（全球数据也在几十 MB 以内）。 */
    private static final long MAX_LIVE_BYTES = 64L * 1024 * 1024;
    private static final long MAX_TILE_BYTES = 4L * 1024 * 1024;

    public enum Tier { FAST, SLOW }

    /** 一次读取的结果：304 时 body 为 null。 */
    public record Payload(int status, String etag, byte[] body, String contentType) {
    }

    private record Live(String etag, byte[] body, Instant fetchedAt) {
    }

    private final SourceProperties.Situation cfg;
    private final ObjectMapper json;
    private final Clock clock;
    private final HttpClient internal;
    private final HttpClient external;
    private final Map<String, Live> live = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Live>> inflight = new ConcurrentHashMap<>();
    private final ByteCache tiles;
    private final ScheduledExecutorService scheduler;
    private volatile Instant feedOkAt;
    private volatile String feedError;
    private volatile Instant layersSyncedAt;

    public SituationService(SourceProperties.Situation cfg, String egressProxy, ObjectMapper json, Clock clock) {
        this.cfg = cfg;
        this.json = json;
        this.clock = clock;
        this.internal = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER);
        if (egressProxy != null && !egressProxy.isBlank()) {
            String[] hp = egressProxy.split(":");
            b.proxy(ProxySelector.of(new InetSocketAddress(hp[0], Integer.parseInt(hp[1]))));
        }
        this.external = b.build();
        this.tiles = new ByteCache(cfg.getTileCacheBytes());
        if (feedEnabled() && !cfg.getFeedLayers().isEmpty()) {
            scheduler = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("situation-layers").factory());
            scheduler.scheduleWithFixedDelay(this::syncLayers, 5, Math.max(30, cfg.getFeedSyncInterval().toSeconds()), TimeUnit.SECONDS);
        } else {
            scheduler = null;
        }
    }

    public boolean feedEnabled() {
        return !cfg.getFeedUrl().isEmpty();
    }

    public boolean tilesEnabled() {
        // 地址需要密钥而没有配置时不提供底图（否则只会取到带水印或被拒的瓦片）
        return !cfg.getTileUrl().isEmpty() && !(cfg.getTileUrl().contains("{key}") && cfg.getTileKey().isEmpty());
    }

    /** 工作台据此决定显示哪些内容：底图、态势图层是否可用，已开启的图层。 */
    public Map<String, Object> config() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("tiles", tilesEnabled());
        m.put("glyphs", !cfg.getGlyphUrl().isEmpty());
        m.put("tile_max_zoom", cfg.getTileMaxZoom());
        m.put("attribution", cfg.getAttribution());
        m.put("feed", feedEnabled());
        m.put("feed_layers", cfg.getFeedLayers().entrySet().stream().filter(Map.Entry::getValue).map(Map.Entry::getKey).toList());
        m.put("feed_ok_at", feedOkAt);
        m.put("feed_error", feedError);
        m.put("layers_synced_at", layersSyncedAt);
        return m;
    }

    // ---------------------------------------------------------------- 态势图层

    /**
     * 读取一档态势数据。视野范围按 0.5 度取整后作为缓存键（同一片区域的用户共用），并原样传给聚合服务过滤密集图层。
     */
    public Payload liveData(Tier tier, Double n, Double s, Double e, Double w, String ifNoneMatch) {
        if (!feedEnabled()) {
            throw new BasiraException(SourceErrors.SITUATION_DISABLED);
        }
        String bbox = "";
        if (n != null && s != null && e != null && w != null) {
            double[] v = {Math.min(90, up(n)), Math.max(-90, down(s)), Math.min(180, up(e)), Math.max(-180, down(w))};
            if (v[0] <= v[1] || !(Math.abs(v[0]) <= 90 && Math.abs(v[1]) <= 90)) {
                throw new BasiraException(SourceErrors.BAD_TILE);
            }
            bbox = "n=" + v[0] + "&s=" + v[1] + "&e=" + v[2] + "&w=" + v[3];
        }
        String key = tier + "|" + bbox;
        Live cur = live.get(key);
        Instant now = clock.instant();
        if (cur == null || cur.fetchedAt().plus(cfg.getLiveCacheTtl()).isBefore(now)) {
            cur = refresh(key, tier, bbox, cur);
        }
        if (ifNoneMatch != null && ifNoneMatch.equals(cur.etag())) {
            return new Payload(304, cur.etag(), null, null);
        }
        return new Payload(200, cur.etag(), cur.body(), "application/json");
    }

    private static double up(double v) {
        return Math.ceil(v * 2) / 2;
    }

    private static double down(double v) {
        return Math.floor(v * 2) / 2;
    }

    /** 同一键同时只向聚合服务发一个请求，其余等待结果。聚合服务失败时有旧数据就继续用旧数据。 */
    private Live refresh(String key, Tier tier, String bbox, Live prev) {
        CompletableFuture<Live> mine = new CompletableFuture<>();
        CompletableFuture<Live> running = inflight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return running.get(cfg.getFeedTimeout().toMillis() + 1000, TimeUnit.MILLISECONDS);
            } catch (Exception ex) {
                if (prev != null) {
                    return prev;
                }
                throw new BasiraException(SourceErrors.SITUATION_UNAVAILABLE);
            }
        }
        try {
            Live next = fetchLive(tier, bbox, prev);
            if (live.size() >= MAX_LIVE_ENTRIES && !live.containsKey(key)) {
                live.entrySet().stream().min(java.util.Comparator.comparing(x -> x.getValue().fetchedAt()))
                        .ifPresent(x -> live.remove(x.getKey()));
            }
            live.put(key, next);
            mine.complete(next);
            return next;
        } catch (RuntimeException ex) {
            mine.completeExceptionally(ex);
            if (prev != null) {
                // 用旧数据，但标记时间，避免每个请求都立即重试
                Live stale = new Live(prev.etag(), prev.body(), clock.instant());
                live.put(key, stale);
                return stale;
            }
            throw ex;
        } finally {
            inflight.remove(key, mine);
        }
    }

    private Live fetchLive(Tier tier, String bbox, Live prev) {
        String url = cfg.getFeedUrl() + "/api/live-data/" + tier.name().toLowerCase(Locale.ROOT) + (bbox.isEmpty() ? "" : "?" + bbox);
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url)).timeout(cfg.getFeedTimeout()).GET();
        if (prev != null && prev.etag() != null) {
            rb.header("If-None-Match", prev.etag());
        }
        try {
            HttpResponse<byte[]> r = internal.send(rb.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() == 304 && prev != null) {
                feedOk();
                return new Live(prev.etag(), prev.body(), clock.instant());
            }
            if (r.statusCode() != 200) {
                throw new IllegalStateException("HTTP " + r.statusCode());
            }
            if (r.body().length > MAX_LIVE_BYTES) {
                throw new IllegalStateException("response too large: " + r.body().length);
            }
            feedOk();
            String etag = r.headers().firstValue("ETag").orElse("W/\"" + Integer.toHexString(java.util.Arrays.hashCode(r.body())) + "\"");
            return new Live(etag, tier == Tier.FAST ? withMilitary(r.body()) : r.body(), clock.instant());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw unavailable(ex);
        } catch (Exception ex) {
            throw unavailable(ex);
        }
    }

    /**
     * 快速档里识别军机（见 {@link MilitaryClassifier}）。结果只取决于上游内容，所以沿用上游的 ETag。
     * 解析失败时原样返回，不影响其他图层。
     */
    byte[] withMilitary(byte[] body) {
        try {
            if (json.readTree(body) instanceof com.fasterxml.jackson.databind.node.ObjectNode root) {
                int moved = MilitaryClassifier.apply(root);
                return moved == 0 ? body : json.writeValueAsBytes(root);
            }
        } catch (Exception ex) {
            log.debug("Military classification skipped: {}", ex.toString());
        }
        return body;
    }

    private void feedOk() {
        feedOkAt = clock.instant();
        feedError = null;
    }

    private BasiraException unavailable(Exception ex) {
        String msg = ex.getClass().getSimpleName() + (ex.getMessage() == null ? "" : ": " + ex.getMessage());
        feedError = msg.length() > 200 ? msg.substring(0, 200) : msg;
        log.warn("Situation feed unavailable: {}", feedError);
        return new BasiraException(SourceErrors.SITUATION_UNAVAILABLE);
    }

    /** 按配置在聚合服务上开启、关闭图层（聚合服务的图层设置是全局的，只由本服务设定）。 */
    public void syncLayers() {
        try {
            byte[] body = json.writeValueAsBytes(Map.of("layers", cfg.getFeedLayers()));
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(cfg.getFeedUrl() + "/api/layers"))
                    .timeout(cfg.getFeedTimeout()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            if (!cfg.getFeedAdminKey().isEmpty()) {
                rb.header("X-Admin-Key", cfg.getFeedAdminKey());
            }
            HttpResponse<String> r = internal.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() / 100 == 2) {
                layersSyncedAt = clock.instant();
            } else {
                log.warn("Situation feed layer sync returned HTTP {}", r.statusCode());
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        } catch (Exception ex) {
            log.warn("Situation feed layer sync failed: {}", ex.toString());
        }
    }

    // ---------------------------------------------------------------- 底图

    public Payload tile(int z, int x, int y) {
        if (!tilesEnabled()) {
            throw new BasiraException(SourceErrors.SITUATION_DISABLED);
        }
        if (z < 0 || z > cfg.getTileMaxZoom() || x < 0 || y < 0 || x >= (1 << z) || y >= (1 << z)) {
            throw new BasiraException(SourceErrors.BAD_TILE);
        }
        String url = tileUrl(cfg.getTileUrl(), z, x, y, cfg.getTileKey());
        return cached("t|" + z + "/" + x + "/" + y, url, "image/");
    }

    /** 填入瓦片坐标和密钥（密钥按查询参数编码）。日志和缓存只用坐标，不出现完整地址。 */
    static String tileUrl(String template, int z, int x, int y, String key) {
        return template.replace("{z}", Integer.toString(z)).replace("{x}", Integer.toString(x)).replace("{y}", Integer.toString(y))
                .replace("{key}", URLEncoder.encode(key == null ? "" : key, StandardCharsets.UTF_8));
    }

    public Payload glyphs(String fontstack, String range) {
        if (cfg.getGlyphUrl().isEmpty()) {
            throw new BasiraException(SourceErrors.SITUATION_DISABLED);
        }
        var m = RANGE.matcher(range == null ? "" : range);
        if (fontstack == null || !FONTSTACK.matcher(fontstack).matches() || !m.matches()) {
            throw new BasiraException(SourceErrors.BAD_TILE);
        }
        int from = Integer.parseInt(m.group(1));
        int to = Integer.parseInt(m.group(2));
        if (from % 256 != 0 || to != from + 255 || to > 65535) {
            throw new BasiraException(SourceErrors.BAD_TILE);
        }
        String url = cfg.getGlyphUrl().replace("{fontstack}", URLEncoder.encode(fontstack, StandardCharsets.UTF_8).replace("+", "%20"))
                .replace("{range}", range);
        return cached("g|" + fontstack + "|" + range, url, null);
    }

    private Payload cached(String key, String url, String typePrefix) {
        ByteCache.Entry hit = tiles.get(key);
        if (hit != null) {
            return new Payload(200, null, hit.body(), hit.contentType());
        }
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(cfg.getTileTimeout())
                    .header("User-Agent", "basira-situation/1.0").GET().build();
            HttpResponse<byte[]> r = external.send(req, HttpResponse.BodyHandlers.ofByteArray());
            String type = r.headers().firstValue("Content-Type").orElse("application/octet-stream");
            if (r.statusCode() == 404) {
                throw new BasiraException(SourceErrors.BAD_TILE);
            }
            if (r.statusCode() != 200 || r.body().length > MAX_TILE_BYTES || (typePrefix != null && !type.startsWith(typePrefix))) {
                throw new IllegalStateException("HTTP " + r.statusCode() + " " + type);
            }
            byte[] body = decoded(r.body(), r.headers().firstValue("Content-Encoding").orElse(""));
            tiles.put(key, new ByteCache.Entry(body, type));
            return new Payload(200, null, body, type);
        } catch (BasiraException ex) {
            throw ex;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new BasiraException(SourceErrors.SITUATION_UNAVAILABLE);
        } catch (Exception ex) {
            log.debug("Tile {} unavailable: {}", key, ex.toString());
            throw new BasiraException(SourceErrors.SITUATION_UNAVAILABLE);
        }
    }

    /**
     * 上游按 gzip 压缩返回的（CARTO 的字形文件带 Content-Encoding: gzip）解压后再缓存、转发：转发时不带上游的
     * Content-Encoding，原样转发压缩数据会让地图库把它当成字形解析而失败。解压后同样受单个文件大小上限约束。
     */
    static byte[] decoded(byte[] body, String encoding) throws java.io.IOException {
        boolean gzip = encoding.toLowerCase(Locale.ROOT).contains("gzip")
                || (body.length > 2 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b);
        if (!gzip) {
            return body;
        }
        try (var in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(body))) {
            byte[] out = in.readNBytes((int) MAX_TILE_BYTES + 1);
            if (out.length > MAX_TILE_BYTES) {
                throw new IllegalStateException("decoded response too large");
            }
            return out;
        }
    }

    @Override
    public void close() {
        if (scheduler != null) {
            scheduler.shutdownNow();
        }
    }

    /** 按字节数上限的先进先淘汰缓存。 */
    static final class ByteCache {
        record Entry(byte[] body, String contentType) {
        }

        private final long max;
        private long size;
        private final LinkedHashMap<String, Entry> map = new LinkedHashMap<>(256, 0.75f, true);

        ByteCache(long max) {
            this.max = max;
        }

        synchronized Entry get(String k) {
            return map.get(k);
        }

        synchronized void put(String k, Entry e) {
            Entry old = map.put(k, e);
            size += e.body().length - (old == null ? 0 : old.body().length);
            var it = map.entrySet().iterator();
            while (size > max && it.hasNext()) {
                var x = it.next();
                size -= x.getValue().body().length;
                it.remove();
            }
        }
    }
}
