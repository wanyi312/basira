package com.basira.source.adapter.rss;

import com.basira.source.adapter.AdapterMode;
import com.basira.source.adapter.Checkpoints;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.FetchResult;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.SourceContext;
import com.basira.source.text.TextCleaner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.springframework.stereotype.Component;

/**
 * RSS 2.0 / Atom 新闻源。配置：{@code {"url": "...", "language": "ar", "max_items": 200}}。
 * <p>
 * 用 ETag / Last-Modified 条件请求，未变化时对方返回 304，本轮没有数据；检查点还记录已处理的最新发布时间，
 * 更早的条目不再处理（重复条目另有内容指纹兜底）。正文取自订阅源中的摘要或全文（{@code content:encoded}）。
 * <p>
 * 新条目入库前抓取原网页（{@link #enrich}，配置 {@code "fulltext": false} 关闭）：提取正文作为素材正文（比订阅源中的摘要完整），
 * 原网页（{@link #MAX_HTML_CHARS} 以内）和最多 {@link #MAX_IMAGES} 张配图（{@code "fulltext_images": false} 关闭）
 * 随原始记录保存在 {@code raw.article}，配图在模型引擎中做文字识别。原网页和配图的域名须登记为信源的出口域名，
 * 否则只保存订阅源中的内容，{@code raw.article.status} 记下原因。
 */
@Component
public class RssAdapter implements SourceAdapter {

    private static final int DEFAULT_MAX_ITEMS = 200;
    /** 原网页保存的字符数上限。 */
    static final int MAX_HTML_CHARS = 1_000_000;
    /** 每条新闻下载的配图数和单张大小上限。 */
    static final int MAX_IMAGES = 3;
    static final int MAX_IMAGE_BYTES = 1_200_000;
    static final int MIN_IMAGE_BYTES = 10_000;
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String name() {
        return "rss";
    }

    @Override
    public String type() {
        return "news";
    }

    @Override
    public AdapterMode mode() {
        return AdapterMode.POLL;
    }

    @Override
    public List<String> validateConfig(JsonNode config) {
        List<String> errors = new ArrayList<>();
        String url = config.path("url").asText("");
        try {
            URI u = URI.create(url);
            if (!"https".equals(u.getScheme()) && !"http".equals(u.getScheme()) || u.getHost() == null) {
                errors.add("url");
            }
        } catch (IllegalArgumentException e) {
            errors.add("url");
        }
        if (config.has("max_items") && (config.path("max_items").asInt(0) < 1 || config.path("max_items").asInt() > 1000)) {
            errors.add("max_items");
        }
        return errors;
    }

    @Override
    public FetchResult fetch(SourceContext ctx, Checkpoints checkpoint) throws Exception {
        Map<String, Object> cp = checkpoint.get("-");
        Map<String, String> headers = new HashMap<>();
        if (cp.get("etag") != null) {
            headers.put("If-None-Match", cp.get("etag").toString());
        }
        if (cp.get("last_modified") != null) {
            headers.put("If-Modified-Since", cp.get("last_modified").toString());
        }
        EgressHttp.Response r = ctx.http().get(URI.create(ctx.config().path("url").asText()), headers);
        if (r.status() == 304) {
            return FetchResult.of(List.of(), Map.of());
        }
        if (r.status() / 100 != 2) {
            throw new IllegalStateException("Feed returned HTTP " + r.status());
        }
        Instant since = cp.get("latest_published") == null ? null : Instant.parse(cp.get("latest_published").toString());
        List<ObjectNode> items = parse(r.body());
        int max = ctx.config().path("max_items").asInt(DEFAULT_MAX_ITEMS);
        Instant now = ctx.clock().instant();
        Instant latest = since;
        List<RawRecord> out = new ArrayList<>();
        for (ObjectNode item : items) {
            if (out.size() >= max) {
                break;
            }
            Instant published = parseDate(item.path("published").asText(null));
            if (published != null && since != null && published.isBefore(since)) {
                continue;
            }
            if (published != null && (latest == null || published.isAfter(latest)) && !published.isAfter(now)) {
                latest = published;
            }
            out.add(new RawRecord("-", item, now));
        }
        Map<String, Object> next = new LinkedHashMap<>();
        if (r.header("etag") != null) {
            next.put("etag", r.header("etag"));
        }
        if (r.header("last-modified") != null) {
            next.put("last_modified", r.header("last-modified"));
        }
        if (latest != null) {
            next.put("latest_published", latest.toString());
        }
        return FetchResult.of(out, Map.of("-", next));
    }

    @Override
    public List<Normalized> normalize(SourceContext ctx, RawRecord raw) {
        JsonNode i = raw.payload();
        String title = TextCleaner.htmlToText(i.path("title").asText(""));
        String content = i.hasNonNull("content") ? TextCleaner.htmlToText(i.path("content").asText()) : "";
        String body = content.isBlank() ? TextCleaner.htmlToText(i.path("summary").asText("")) : content;
        if (title.isBlank() && body.isBlank()) {
            throw new IllegalArgumentException("Feed item has neither title nor body");
        }
        String link = i.path("link").asText(null);
        String id = i.hasNonNull("id") ? i.path("id").asText() : link;
        if (id == null) {
            throw new IllegalArgumentException("Feed item has neither id nor link");
        }
        Instant published = parseDate(i.path("published").asText(null));
        String lang = i.hasNonNull("language") ? i.path("language").asText() : ctx.config().path("language").asText(null);
        return List.of(new Normalized.TextItem(id, link, title, body, TextCleaner.clean(i.path("author").asText(null)),
                published, lang, null, null, i));
    }

    @Override
    public Normalized.TextItem enrich(SourceContext ctx, Normalized.TextItem item) {
        if (!ctx.config().path("fulltext").asBoolean(true) || item.url() == null) {
            return item;
        }
        ObjectNode article = JSON.createObjectNode();
        article.put("url", item.url());
        article.put("fetched_at", ctx.clock().instant().toString());
        String body = item.body();
        try {
            URI url = URI.create(item.url().trim());
            EgressHttp.Response r = ctx.http().get(url, Map.of("Accept", "text/html,application/xhtml+xml"));
            article.put("http_status", r.status());
            String type = r.header("content-type") == null ? "" : r.header("content-type").toLowerCase(Locale.ROOT);
            if (r.status() / 100 != 2) {
                article.put("status", "HTTP_ERROR");
            } else if (!type.isEmpty() && !type.contains("html")) {
                article.put("status", "NOT_HTML");
            } else {
                String html = new String(r.body(), charset(type, r.body()));
                article.put("html", html.length() > MAX_HTML_CHARS ? html.substring(0, MAX_HTML_CHARS) : html);
                article.put("html_truncated", html.length() > MAX_HTML_CHARS);
                ArticlePage.Article a = ArticlePage.parse(html, url);
                // 全文比订阅源中的内容短（付费墙、只有导语），用订阅源中的
                if (a.text() != null && a.text().length() > (body == null ? 0 : body.length())) {
                    body = a.text();
                    article.put("status", "OK");
                    article.put("text_via", a.via());
                } else {
                    article.put("status", "NO_ARTICLE_TEXT");
                }
                article.put("text_chars", a.text() == null ? 0 : a.text().length());
                if (ctx.config().path("fulltext_images").asBoolean(true)) {
                    article.set("images", images(ctx, a.images(), article));
                }
            }
        } catch (EgressHttp.EgressDeniedException e) {
            article.put("status", "EGRESS_DENIED");
            article.put("error", e.getMessage());
        } catch (EgressHttp.RateLimitedException e) {
            article.put("status", "RATE_LIMITED");
        } catch (RuntimeException e) {
            article.put("status", "FETCH_FAILED");
            article.put("error", String.valueOf(e.getMessage()));
        }
        ObjectNode raw = item.raw() instanceof ObjectNode o ? o.deepCopy() : JSON.createObjectNode();
        raw.set("article", article);
        return new Normalized.TextItem(item.externalId(), item.url(), item.title(), body, item.author(), item.publishedAt(),
                item.language(), item.lat(), item.lng(), raw);
    }

    /** 下载配图（JPEG、PNG 以外的、太小的、太大的不要），base64 保存；失败的只记下地址和原因。 */
    private static com.fasterxml.jackson.databind.node.ArrayNode images(SourceContext ctx, List<URI> urls, ObjectNode article) {
        com.fasterxml.jackson.databind.node.ArrayNode out = JSON.createArrayNode();
        List<String> skipped = new ArrayList<>();
        for (URI u : urls) {
            if (out.size() >= MAX_IMAGES) {
                break;
            }
            try {
                EgressHttp.Response r = ctx.http().get(u, Map.of("Accept", "image/jpeg,image/png"));
                String type = r.header("content-type") == null ? "" : r.header("content-type").toLowerCase(Locale.ROOT).split(";")[0].strip();
                byte[] b = r.body();
                if (r.status() / 100 != 2 || !(type.equals("image/jpeg") || type.equals("image/png"))
                        || b.length < MIN_IMAGE_BYTES || b.length > MAX_IMAGE_BYTES) {
                    skipped.add(u + " " + r.status() + " " + type + " " + b.length);
                    continue;
                }
                ObjectNode img = JSON.createObjectNode();
                img.put("url", u.toString());
                img.put("mime_type", type);
                img.put("size_bytes", b.length);
                img.put("data", java.util.Base64.getEncoder().encodeToString(b));
                out.add(img);
            } catch (EgressHttp.EgressDeniedException e) {
                skipped.add(u + " EGRESS_DENIED");
            } catch (RuntimeException e) {
                skipped.add(u + " " + e.getMessage());
            }
        }
        if (!skipped.isEmpty()) {
            com.fasterxml.jackson.databind.node.ArrayNode s = article.putArray("images_skipped");
            skipped.stream().limit(10).forEach(s::add);
        }
        return out;
    }

    /** 响应头中的编码，没有时看网页开头的 {@code <meta charset>}，都没有按 UTF-8。 */
    static java.nio.charset.Charset charset(String contentType, byte[] body) {
        java.util.regex.Pattern p = java.util.regex.Pattern.compile("charset=[\"']?([\\w.-]+)", java.util.regex.Pattern.CASE_INSENSITIVE);
        java.util.regex.Matcher m = p.matcher(contentType);
        if (!m.find()) {
            m = p.matcher(new String(body, 0, Math.min(body.length, 4096), java.nio.charset.StandardCharsets.ISO_8859_1));
            if (!m.find()) {
                return java.nio.charset.StandardCharsets.UTF_8;
            }
        }
        try {
            return java.nio.charset.Charset.forName(m.group(1));
        } catch (RuntimeException e) {
            return java.nio.charset.StandardCharsets.UTF_8; // 不认识的编码
        }
    }

    @Override
    public HealthProbe probe(SourceContext ctx) {
        long start = System.nanoTime();
        try {
            EgressHttp.Response r = ctx.http().get(URI.create(ctx.config().path("url").asText()), Map.of());
            long ms = (System.nanoTime() - start) / 1_000_000;
            boolean ok = r.status() / 100 == 2;
            if (ok) {
                parse(r.body());
            }
            return new HealthProbe(ok, ms, r.status(), ok ? null : "HTTP " + r.status(), Map.of());
        } catch (Exception e) {
            return new HealthProbe(false, (System.nanoTime() - start) / 1_000_000, null, e.getMessage(), Map.of());
        }
    }

    // ---------- 解析 ----------

    /** 解析 RSS 2.0 的 item 或 Atom 的 entry，统一为 id、title、link、summary、content、author、published。 */
    static List<ObjectNode> parse(byte[] xml) throws XMLStreamException {
        XMLInputFactory f = XMLInputFactory.newFactory();
        // 禁止 DTD 和外部实体（XXE）
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        f.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true);
        XMLStreamReader x = f.createXMLStreamReader(new ByteArrayInputStream(xml));
        List<ObjectNode> items = new ArrayList<>();
        ObjectNode cur = null;
        String feedLang = null;
        boolean sawFeed = false;
        int depth = 0;
        int itemDepth = -1;
        try {
            while (x.hasNext()) {
                int ev = x.next();
                if (ev == XMLStreamConstants.START_ELEMENT) {
                    depth++;
                    String name = x.getLocalName().toLowerCase(Locale.ROOT);
                    if (depth == 1) {
                        sawFeed = name.equals("rss") || name.equals("feed") || name.equals("rdf");
                        String lang = x.getAttributeValue("http://www.w3.org/XML/1998/namespace", "lang");
                        if (lang != null) {
                            feedLang = lang;
                        }
                    }
                    if (cur == null && (name.equals("item") || name.equals("entry"))) {
                        cur = JSON.createObjectNode();
                        itemDepth = depth;
                        continue;
                    }
                    if (cur == null) {
                        if (name.equals("language") && depth <= 3) {
                            feedLang = x.getElementText().trim();
                            depth--;
                        }
                        continue;
                    }
                    if (depth != itemDepth + 1) {
                        continue;
                    }
                    String ns = x.getNamespaceURI();
                    switch (name) {
                        case "title" -> { cur.put("title", text(x)); depth--; }
                        case "link" -> {
                            String href = x.getAttributeValue(null, "href");
                            String rel = x.getAttributeValue(null, "rel");
                            if (href != null) {
                                if (rel == null || rel.equals("alternate")) {
                                    cur.put("link", href.trim());
                                }
                            } else {
                                cur.put("link", text(x).trim());
                                depth--;
                            }
                        }
                        case "guid", "id" -> { cur.put("id", text(x).trim()); depth--; }
                        case "description", "summary" -> { cur.put("summary", text(x)); depth--; }
                        case "encoded", "content" -> {
                            // 只认 RSS 内容模块的 content:encoded 和 Atom 的 content；Media RSS 的 media:content 是图片、视频，不是正文
                            boolean body = name.equals("encoded") ? ns != null && ns.contains("purl.org/rss/1.0/modules/content")
                                    : ns == null || ns.isEmpty() || ns.equals("http://www.w3.org/2005/Atom");
                            if (body) {
                                cur.put("content", text(x));
                                depth--;
                            }
                        }
                        case "pubdate", "published", "date" -> { cur.put("published", text(x).trim()); depth--; }
                        case "updated" -> {
                            String v = text(x).trim();
                            depth--;
                            if (!cur.has("published")) {
                                cur.put("published", v);
                            }
                        }
                        case "author", "creator" -> {
                            if (x.getEventType() == XMLStreamConstants.START_ELEMENT && name.equals("author")) {
                                String a = authorText(x);
                                cur.put("author", a);
                            } else {
                                cur.put("author", text(x).trim());
                            }
                            depth--;
                        }
                        default -> { }
                    }
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    if (cur != null && depth == itemDepth) {
                        if (feedLang != null && !cur.has("language")) {
                            cur.put("language", feedLang.toLowerCase(Locale.ROOT).split("[-_]")[0]);
                        }
                        items.add(cur);
                        cur = null;
                        itemDepth = -1;
                    }
                    depth--;
                }
            }
        } finally {
            x.close();
        }
        if (!sawFeed) {
            throw new IllegalArgumentException("Not an RSS or Atom document");
        }
        return items;
    }

    /** 读取元素的全部文字（含 CDATA；子元素的文字也读出，如 XHTML 内容）。读完后位于结束标签。 */
    private static String text(XMLStreamReader x) throws XMLStreamException {
        StringBuilder sb = new StringBuilder();
        int level = 1;
        while (level > 0 && x.hasNext()) {
            int ev = x.next();
            switch (ev) {
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> sb.append(x.getText());
                case XMLStreamConstants.START_ELEMENT -> level++;
                case XMLStreamConstants.END_ELEMENT -> level--;
                default -> { }
            }
        }
        return sb.toString();
    }

    /** Atom 的 author 是 {@code <author><name>..</name></author>}；RSS 的是文字。 */
    private static String authorText(XMLStreamReader x) throws XMLStreamException {
        StringBuilder plain = new StringBuilder();
        String name = null;
        int level = 1;
        while (level > 0 && x.hasNext()) {
            int ev = x.next();
            if (ev == XMLStreamConstants.START_ELEMENT) {
                level++;
                if (x.getLocalName().equals("name")) {
                    name = text(x).trim();
                    level--;
                }
            } else if (ev == XMLStreamConstants.END_ELEMENT) {
                level--;
            } else if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) {
                plain.append(x.getText());
            }
        }
        return name != null ? name : plain.toString().trim();
    }

    static Instant parseDate(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        String s = v.trim();
        try {
            return OffsetDateTime.parse(s).toInstant();
        } catch (DateTimeParseException ignored) {
            // RSS 使用 RFC 822 格式
        }
        try {
            return ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException ignored) {
            // 时区写成缩写（如 EST）、日期一位数等
        }
        for (String p : new String[] {"EEE, d MMM yyyy HH:mm:ss zzz", "d MMM yyyy HH:mm:ss Z", "EEE, d MMM yyyy HH:mm Z"}) {
            try {
                return ZonedDateTime.parse(s, DateTimeFormatter.ofPattern(p, Locale.ENGLISH)).toInstant();
            } catch (DateTimeParseException ignored) {
                // 试下一个格式
            }
        }
        return null;
    }
}
