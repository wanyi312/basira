package com.basira.source.adapter.search;

import com.basira.source.adapter.AdapterMode;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.SourceContext;
import com.basira.source.adapter.social.ApifySocialAdapter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/**
 * 讯飞搜索（按需搜索，信源设计 3.1）。接口形式按演示系统的用法实现，<b>正式接入前需要按讯飞提供的接口文档核对</b>
 * （待确认清单第 59 项）：
 * <ul>
 *   <li>{@code GET {base_url}?appId=&query=&pageNum=1&pageSize=(≤20)&pipeline=}，鉴权参数 {@code host}、{@code date}、
 *       {@code authorization} 附在 URL 上：HMAC-SHA256 签名原文 {@code "host: …\ndate: …\nGET {path} HTTP/1.1"}。</li>
 *   <li>响应 {@code {"success": true, "data": {"documents": [{"name", "summary", "content", "url", "published_date"}]}}}。</li>
 * </ul>
 * 配置：{@code {"app_id": "…", "base_url": "…", "pipeline": "overseas", "language": "ar"}}。凭据文件是 JSON
 * {@code {"api_key": "…", "api_secret": "…"}}，只从凭据目录读取，不写日志。演示中写在代码里的密钥已作废，不能再用。
 */
@Component
public class XunfeiSearchAdapter implements SourceAdapter {

    static final String DEFAULT_BASE = "https://cbm-search-api.cn-huabei-1.xf-yun.com/biz/search";
    static final DateTimeFormatter RFC1123 = DateTimeFormatter.RFC_1123_DATE_TIME.withLocale(Locale.US);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm[:ss]");

    @Override
    public String name() {
        return "xunfei";
    }

    @Override
    public String type() {
        return "search";
    }

    @Override
    public AdapterMode mode() {
        return AdapterMode.ON_DEMAND;
    }

    @Override
    public List<String> validateConfig(JsonNode c) {
        List<String> errors = new ArrayList<>();
        if (!c.path("app_id").asText("").matches("[A-Za-z0-9_-]{1,64}")) {
            errors.add("app_id");
        }
        String base = c.path("base_url").asText(DEFAULT_BASE);
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            errors.add("base_url");
        }
        if (!c.path("pipeline").asText("overseas").matches("[a-z_]{1,32}")) {
            errors.add("pipeline");
        }
        return errors;
    }

    @Override
    public List<Normalized.TextItem> search(SourceContext ctx, String query, int limit) throws Exception {
        URI uri = signedUri(ctx, query, Math.min(20, Math.max(1, limit)));
        EgressHttp.Response r = ctx.http().get(uri, Map.of("Accept", "application/json"));
        if (r.status() == 401 || r.status() == 403) {
            throw new IllegalStateException("Xunfei search rejected the credentials (HTTP " + r.status() + ")");
        }
        if (r.status() / 100 != 2) {
            throw new IllegalStateException("Xunfei search returned HTTP " + r.status());
        }
        JsonNode body = JSON.readTree(r.body());
        if (!body.path("success").asBoolean(false) || !body.path("data").path("documents").isArray()) {
            String msg = body.path("message").asText("no documents");
            throw new IllegalStateException("Xunfei search failed: " + msg.substring(0, Math.min(200, msg.length())));
        }
        List<Normalized.TextItem> out = new ArrayList<>();
        String lang = ctx.config().path("language").asText(null);
        for (JsonNode d : body.path("data").path("documents")) {
            String url = d.path("url").asText("");
            String title = first(d, "name", "title");
            String content = first(d, "content", "summary");
            if (url.isBlank() || (title == null && content == null)) {
                continue;
            }
            out.add(new Normalized.TextItem("xf:" + sha(url), url, title == null ? url : title, content == null ? "" : content, null,
                    time(d.get("published_date")), lang, null, null, d));
            if (out.size() >= limit) {
                break;
            }
        }
        return out;
    }

    URI signedUri(SourceContext ctx, String query, int pageSize) throws Exception {
        JsonNode cred = JSON.readTree(ctx.credential().orElseThrow(() -> new IllegalStateException("Xunfei credential is not configured")));
        String key = cred.path("api_key").asText("");
        String secret = cred.path("api_secret").asText("");
        if (key.isBlank() || secret.isBlank()) {
            throw new IllegalStateException("Xunfei credential must contain api_key and api_secret");
        }
        URI base = URI.create(ctx.config().path("base_url").asText(DEFAULT_BASE));
        String date = RFC1123.format(ZonedDateTime.ofInstant(ctx.clock().instant(), ZoneOffset.UTC));
        String path = base.getRawPath() == null || base.getRawPath().isEmpty() ? "/" : base.getRawPath();
        String origin = "host: " + base.getHost() + "\ndate: " + date + "\nGET " + path + " HTTP/1.1";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = Base64.getEncoder().encodeToString(mac.doFinal(origin.getBytes(StandardCharsets.UTF_8)));
        String auth = Base64.getEncoder().encodeToString(("api_key=\"" + key + "\", algorithm=\"hmac-sha256\", "
                + "headers=\"host date request-line\", signature=\"" + signature + "\"").getBytes(StandardCharsets.UTF_8));
        Map<String, String> q = new LinkedHashMap<>();
        q.put("appId", ctx.config().path("app_id").asText());
        q.put("query", query);
        q.put("pageNum", "1");
        q.put("pageSize", String.valueOf(pageSize));
        q.put("pipeline", ctx.config().path("pipeline").asText("overseas"));
        q.put("host", base.getHost());
        q.put("date", date);
        q.put("authorization", auth);
        StringBuilder sb = new StringBuilder(base.getScheme()).append("://").append(base.getRawAuthority()).append(path).append('?');
        q.forEach((k, v) -> sb.append(k).append('=').append(URLEncoder.encode(v, StandardCharsets.UTF_8)).append('&'));
        sb.setLength(sb.length() - 1);
        return URI.create(sb.toString());
    }

    static Instant time(JsonNode n) {
        Instant t = ApifySocialAdapter.time(n);
        if (t != null || n == null || n.isNull()) {
            return t;
        }
        String s = n.asText().strip();
        try {
            return LocalDateTime.parse(s, LOCAL).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException ignored) {
            // 下一种格式
        }
        try {
            return LocalDate.parse(s).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String first(JsonNode d, String... names) {
        for (String n : names) {
            String v = d.path(n).asText("").strip();
            if (!v.isEmpty()) {
                return v;
            }
        }
        return null;
    }

    private static String sha(String s) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))).substring(0, 24);
    }

    @Override
    public List<Normalized> normalize(SourceContext ctx, RawRecord raw) {
        return List.of(); // 按需信源不走定时采集
    }

    @Override
    public HealthProbe probe(SourceContext ctx) {
        long start = System.nanoTime();
        try {
            List<Normalized.TextItem> r = search(ctx, ctx.config().path("probe_query").asText("news"), 1);
            return new HealthProbe(true, (System.nanoTime() - start) / 1_000_000, 200, null, Map.of("results", r.size()));
        } catch (Exception e) {
            return new HealthProbe(false, (System.nanoTime() - start) / 1_000_000, null, e.getMessage(), Map.of());
        }
    }
}
