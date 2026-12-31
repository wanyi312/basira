package com.basira.source.adapter.social;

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
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 社交媒体（X、Telegram 公开频道）经 Apify 采集（待确认清单第 57 项）。每轮同步运行一次 Apify Actor，取回数据集条目：
 * <pre>
 * {"platform": "x",                                   // x | telegram
 *  "actor": "apidojo~tweet-scraper",                  // Actor ID（用户名~名称）
 *  "input": {"searchTerms": ["from:CENTCOM"], "sort": "Latest"},   // Actor 的输入，原样传入
 *  "since_param": "start", "since_format": "date",    // 可选：把检查点时间写入输入中的哪个字段，格式 date | iso | epoch
 *  "max_items": 100, "max_items_param": "maxItems",   // 每轮最多条数（计费保护），写入输入中的哪个字段
 *  "timeout_seconds": 120,                            // Actor 运行超时（Apify 同步接口最长 300 秒）
 *  "lookback_hours": 24,                              // 第一次采集往前取多久
 *  "language": "ar",                                  // 可选：条目没有语言时使用
 *  "fields": {"text": "content.text"}}                // 可选：覆盖输出字段（点分路径）
 * </pre>
 * 密钥（Apify API Token）放在凭据引用中，以 Authorization 头发送；出口域名登记 {@code api.apify.com}。
 * 按次计费：信源的每日调用上限由框架控制（每轮 1 次调用），单轮条数由 max_items 控制。
 * 检查点记录取到的最新发布时间；同一条帖文由框架按内容去重。Actor 返回失败或超时时如实报错，不补充数据。
 */
@Component
public class ApifySocialAdapter implements SourceAdapter {

    static final String DEFAULT_BASE = "https://api.apify.com";
    static final Set<String> PLATFORMS = Set.of("x", "telegram");
    static final Pattern ACTOR = Pattern.compile("[A-Za-z0-9_.-]{1,64}~[A-Za-z0-9_.-]{1,64}|[A-Za-z0-9]{17}");
    static final int MAX_ITEMS_LIMIT = 1000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TWITTER = DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss Z yyyy", Locale.ENGLISH);

    /** 默认字段（依次尝试），覆盖常见的 X、Telegram Actor 的输出格式。 */
    static final Map<String, Map<String, List<String>>> DEFAULT_FIELDS = Map.of(
            "x", Map.of(
                    "id", List.of("id", "id_str", "tweetId"),
                    "text", List.of("fullText", "full_text", "text"),
                    "url", List.of("url", "twitterUrl", "tweetUrl"),
                    "time", List.of("createdAt", "created_at", "timestamp"),
                    "author", List.of("author.userName", "user.screen_name", "author.username", "username"),
                    "language", List.of("lang", "language")),
            "telegram", Map.of(
                    "id", List.of("id", "messageId", "message_id"),
                    "text", List.of("text", "message", "content", "description"),
                    "url", List.of("url", "link", "messageUrl", "postUrl"),
                    "time", List.of("date", "timestamp", "dateTime", "datetime", "postedAt"),
                    "author", List.of("channel", "channelName", "chatUsername", "username", "channel.username"),
                    "language", List.of("language", "lang")));

    @Override
    public String name() {
        return "apify";
    }

    @Override
    public String type() {
        return "osint";
    }

    @Override
    public AdapterMode mode() {
        return AdapterMode.POLL;
    }

    @Override
    public List<String> validateConfig(JsonNode c) {
        List<String> errors = new ArrayList<>();
        if (!PLATFORMS.contains(c.path("platform").asText(""))) {
            errors.add("platform");
        }
        if (!ACTOR.matcher(c.path("actor").asText("")).matches()) {
            errors.add("actor");
        }
        if (!c.path("input").isMissingNode() && !c.path("input").isObject()) {
            errors.add("input");
        }
        int max = c.path("max_items").asInt(100);
        if (max < 1 || max > MAX_ITEMS_LIMIT) {
            errors.add("max_items");
        }
        int timeout = c.path("timeout_seconds").asInt(120);
        if (timeout < 10 || timeout > 300) {
            errors.add("timeout_seconds");
        }
        String fmt = c.path("since_format").asText("iso");
        if (!Set.of("date", "iso", "epoch").contains(fmt)) {
            errors.add("since_format");
        }
        JsonNode f = c.path("fields");
        if (!f.isMissingNode() && !f.isObject()) {
            errors.add("fields");
        }
        String base = c.path("base_url").asText(DEFAULT_BASE);
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            errors.add("base_url");
        }
        return errors;
    }

    @Override
    public FetchResult fetch(SourceContext ctx, Checkpoints checkpoint) throws Exception {
        JsonNode c = ctx.config();
        String token = ctx.credential().filter(t -> !t.isBlank())
                .orElseThrow(() -> new IllegalStateException("Apify API token is not configured (credential_ref)"));
        Instant now = ctx.clock().instant();
        Object saved = checkpoint.get("-").get("since");
        Instant since = saved == null ? now.minus(Duration.ofHours(Math.max(1, c.path("lookback_hours").asInt(24))))
                : Instant.parse(saved.toString());

        ObjectNode input = c.path("input").isObject() ? ((ObjectNode) c.path("input")).deepCopy() : JSON.createObjectNode();
        int max = Math.min(MAX_ITEMS_LIMIT, Math.max(1, c.path("max_items").asInt(100)));
        input.put(c.path("max_items_param").asText("maxItems"), max);
        if (c.hasNonNull("since_param")) {
            String fmt = c.path("since_format").asText("iso");
            String p = c.path("since_param").asText();
            switch (fmt) {
                case "date" -> input.put(p, DateTimeFormatter.ISO_LOCAL_DATE.format(since.atZone(ZoneOffset.UTC)));
                case "epoch" -> input.put(p, since.getEpochSecond());
                default -> input.put(p, since.toString());
            }
        }
        int timeout = Math.min(300, Math.max(10, c.path("timeout_seconds").asInt(120)));
        String actor = c.path("actor").asText();
        URI uri = URI.create(c.path("base_url").asText(DEFAULT_BASE) + "/v2/acts/" + actor
                + "/run-sync-get-dataset-items?format=json&clean=true&timeout=" + timeout);
        EgressHttp.Response r = ctx.http().post(uri, Map.of("Authorization", "Bearer " + token.strip(),
                "Content-Type", "application/json", "Accept", "application/json"), JSON.writeValueAsBytes(input),
                Duration.ofSeconds(timeout + 15L));
        if (r.status() == 408) {
            throw new IllegalStateException("Apify actor run timed out after " + timeout + "s");
        }
        if (r.status() == 402) {
            throw new IllegalStateException("Apify usage limit reached (HTTP 402)");
        }
        if (r.status() / 100 != 2) {
            String msg = "";
            try {
                msg = JSON.readTree(r.body()).path("error").path("message").asText("");
            } catch (Exception ignored) {
                // 非 JSON 错误
            }
            throw new IllegalStateException("Apify returned HTTP " + r.status() + (msg.isEmpty() ? "" : ": " + msg));
        }
        JsonNode items = JSON.readTree(r.body());
        if (!items.isArray()) {
            throw new IllegalStateException("Unexpected Apify response");
        }
        String platform = c.path("platform").asText();
        List<RawRecord> out = new ArrayList<>();
        Instant newest = since;
        for (JsonNode it : items) {
            out.add(new RawRecord("-", it, now));
            Instant t = time(first(it, fields(c, platform, "time")));
            if (t != null && t.isAfter(newest) && !t.isAfter(now)) {
                newest = t;
            }
        }
        Map<String, Object> cp = new LinkedHashMap<>();
        cp.put("since", newest.toString());
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("actor", actor);
        detail.put("items_last_run", items.size());
        if (items.size() >= max) {
            detail.put("max_items_reached", true); // 可能还有更多：提示调大 max_items 或缩短周期
        }
        return new FetchResult(out, Map.of("-", cp), List.of(), detail);
    }

    @Override
    public List<Normalized> normalize(SourceContext ctx, RawRecord raw) {
        JsonNode c = ctx.config();
        String platform = c.path("platform").asText("x");
        JsonNode it = raw.payload();
        String id = text(first(it, fields(c, platform, "id")));
        String body = text(first(it, fields(c, platform, "text")));
        if (id == null || body == null || body.isBlank()) {
            throw new IllegalArgumentException("item without id or text");
        }
        if (platform.equals("x") && (it.path("isRetweet").asBoolean(false) || it.path("retweeted_status").isObject())) {
            return List.of(); // 转推：原帖单独采集，不重复入库
        }
        String author = text(first(it, fields(c, platform, "author")));
        String url = text(first(it, fields(c, platform, "url")));
        if (url == null && platform.equals("telegram") && author != null) {
            url = "https://t.me/" + author.replaceFirst("^@", "") + "/" + id;
        }
        String lang = text(first(it, fields(c, platform, "language")));
        if (lang == null || lang.isBlank() || lang.equals("und")) {
            lang = c.hasNonNull("language") ? c.path("language").asText() : null;
        }
        String externalId = platform + ":" + (platform.equals("telegram") && author != null ? author.replaceFirst("^@", "") + "/" : "") + id;
        String title = (author == null ? "" : "@" + author.replaceFirst("^@", "") + ": ") + snippet(body, 80);
        return List.of(new Normalized.TextItem(externalId, url, title, body, author, time(first(it, fields(c, platform, "time"))),
                lang, null, null, it));
    }

    @Override
    public HealthProbe probe(SourceContext ctx) {
        // 不运行 Actor（按次计费）：只检查令牌和 Actor 是否可访问
        long start = System.nanoTime();
        try {
            String token = ctx.credential().filter(t -> !t.isBlank())
                    .orElseThrow(() -> new IllegalStateException("Apify API token is not configured (credential_ref)"));
            URI uri = URI.create(ctx.config().path("base_url").asText(DEFAULT_BASE) + "/v2/acts/" + ctx.config().path("actor").asText());
            EgressHttp.Response r = ctx.http().get(uri, Map.of("Authorization", "Bearer " + token.strip()));
            long ms = (System.nanoTime() - start) / 1_000_000;
            return r.status() / 100 == 2 ? new HealthProbe(true, ms, r.status(), null, Map.of())
                    : new HealthProbe(false, ms, r.status(), "Apify returned HTTP " + r.status(), Map.of());
        } catch (Exception e) {
            return new HealthProbe(false, (System.nanoTime() - start) / 1_000_000, null, e.getMessage(), Map.of());
        }
    }

    // ---------------------------------------------------------------- 字段

    static List<String> fields(JsonNode config, String platform, String field) {
        JsonNode o = config.path("fields").path(field);
        if (o.isTextual()) {
            return List.of(o.asText());
        }
        return DEFAULT_FIELDS.getOrDefault(platform, DEFAULT_FIELDS.get("x")).get(field);
    }

    static JsonNode first(JsonNode item, List<String> paths) {
        for (String p : paths) {
            JsonNode n = item;
            for (String part : p.split("\\.")) {
                n = n.path(part);
            }
            if (!n.isMissingNode() && !n.isNull() && !(n.isTextual() && n.asText().isBlank())) {
                return n;
            }
        }
        return null;
    }

    private static String text(JsonNode n) {
        return n == null ? null : n.isValueNode() ? n.asText() : null;
    }

    /** ISO-8601、Unix 秒或毫秒、X 的 "Wed Dec 11 08:30:02 +0000 2024"。无法识别时为空。 */
    public static Instant time(JsonNode n) {
        if (n == null) {
            return null;
        }
        if (n.isNumber()) {
            long v = n.asLong();
            return v > 100_000_000_000L ? Instant.ofEpochMilli(v) : Instant.ofEpochSecond(v);
        }
        String s = n.asText().strip();
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (RuntimeException ignored) {
            // 下一种格式
        }
        try {
            return Instant.parse(s);
        } catch (RuntimeException ignored) {
            // 下一种格式
        }
        try {
            return ZonedDateTime.parse(s, TWITTER).toInstant();
        } catch (RuntimeException ignored) {
            // 下一种格式
        }
        if (s.matches("\\d{9,13}")) {
            long v = Long.parseLong(s);
            return v > 100_000_000_000L ? Instant.ofEpochMilli(v) : Instant.ofEpochSecond(v);
        }
        return null;
    }

    private static String snippet(String s, int max) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
