package com.basira.source.adapter.rss;

import com.basira.source.text.TextCleaner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

/**
 * 新闻网页的正文和配图。正文依次取：
 * <ol>
 *   <li>结构化数据（JSON-LD）中的 {@code articleBody}：多数新闻网站为搜索引擎提供，最干净；</li>
 *   <li>{@code <article>} 元素中的段落（有多个时取文字最多的）；</li>
 *   <li>段落文字最多的容器（直接子元素中 {@code <p>} 的文字总长）。</li>
 * </ol>
 * 导航、页眉页脚、侧栏、脚本、表单、图注等不算正文。段落之间空行分隔。
 * 配图：{@code og:image} 和正文中的图片（去掉图标、头像、跟踪像素、矢量图和动图），按出现顺序。
 */
final class ArticlePage {

    /** 正文和配图地址。{@code via} 为正文取自哪里：jsonld、article、density；没有正文为 null。 */
    record Article(String text, String via, List<URI> images) {
    }

    /** 少于此字数的不算正文（可能是付费墙、跳转页、只有导语的页面）。 */
    static final int MIN_TEXT = 200;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NOT_BODY = "script, style, noscript, nav, header, footer, aside, form, figcaption, "
            + "button, iframe, svg, [role=navigation], [role=complementary], [aria-hidden=true]";

    private ArticlePage() {
    }

    static Article parse(String html, URI base) {
        Document doc = Jsoup.parse(html, base.toString());
        List<URI> images = images(doc);
        String fromLd = jsonLdBody(doc);
        if (fromLd != null && fromLd.length() >= MIN_TEXT) {
            return new Article(fromLd, "jsonld", images);
        }
        doc.select(NOT_BODY).remove();
        String best = null;
        for (Element a : doc.select("article")) {
            String t = paragraphs(a);
            if (best == null || t.length() > best.length()) {
                best = t;
            }
        }
        if (best != null && best.length() >= MIN_TEXT) {
            return new Article(best, "article", images);
        }
        Element densest = null;
        int most = 0;
        Set<Element> parents = new LinkedHashSet<>();
        for (Element p : doc.select("p")) {
            if (p.parent() != null) {
                parents.add(p.parent());
            }
        }
        for (Element c : parents) {
            int n = 0;
            for (Element p : c.children()) {
                if (p.tagName().equals("p")) {
                    n += p.text().length();
                }
            }
            if (n > most) {
                most = n;
                densest = c;
            }
        }
        if (densest != null) {
            String t = paragraphs(densest);
            if (t.length() >= MIN_TEXT) {
                return new Article(t, "density", images);
            }
        }
        return new Article(null, null, images);
    }

    /** 容器中的段落、小标题、列表项，按顺序，空行分隔。 */
    private static String paragraphs(Element root) {
        List<String> out = new ArrayList<>();
        for (Element e : root.select("p, h2, h3, h4, li, blockquote")) {
            // 嵌套的（列表项中的段落等）只取最外层，避免重复
            if (insideBlock(e, root)) {
                continue;
            }
            String t = TextCleaner.clean(e.text());
            if (t != null && !t.isBlank()) {
                out.add(t);
            }
        }
        return String.join("\n\n", out);
    }

    private static boolean insideBlock(Element e, Element root) {
        for (Element x = e.parent(); x != null && x != root; x = x.parent()) {
            if (isBlock(x)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlock(Element e) {
        return switch (e.tagName()) {
            case "p", "h2", "h3", "h4", "li", "blockquote" -> true;
            default -> false;
        };
    }

    private static String jsonLdBody(Document doc) {
        String best = null;
        for (Element s : doc.select("script[type=application/ld+json]")) {
            try {
                String b = articleBody(JSON.readTree(s.data()), 0);
                if (b != null && (best == null || b.length() > best.length())) {
                    best = b;
                }
            } catch (Exception e) {
                // 结构化数据写错了：看下一段
            }
        }
        if (best == null) {
            return null;
        }
        // articleBody 可能带 HTML，段落以换行分隔
        String text = best.contains("<") ? TextCleaner.htmlToText(best) : best;
        List<String> paras = new ArrayList<>();
        for (String p : text.split("\\n+")) {
            String t = TextCleaner.clean(p);
            if (t != null && !t.isBlank()) {
                paras.add(t);
            }
        }
        return String.join("\n\n", paras);
    }

    private static String articleBody(JsonNode n, int depth) {
        if (n == null || depth > 6) {
            return null;
        }
        if (n.isArray()) {
            String best = null;
            for (JsonNode c : n) {
                String b = articleBody(c, depth + 1);
                if (b != null && (best == null || b.length() > best.length())) {
                    best = b;
                }
            }
            return best;
        }
        if (n.isObject()) {
            if (n.path("articleBody").isTextual()) {
                return n.path("articleBody").asText();
            }
            return articleBody(n.path("@graph"), depth + 1);
        }
        return null;
    }

    private static List<URI> images(Document doc) {
        Set<String> urls = new LinkedHashSet<>();
        for (Element m : doc.select("meta[property=og:image], meta[name=twitter:image]")) {
            urls.add(m.absUrl("content").isEmpty() ? m.attr("content") : m.absUrl("content"));
        }
        Element scope = doc.selectFirst("article");
        for (Element img : (scope == null ? doc.body() : scope).select("img")) {
            if (img.closest("nav, header, footer, aside") != null) {
                continue;
            }
            Integer w = size(img.attr("width"));
            Integer h = size(img.attr("height"));
            if (w != null && w < 300 || h != null && h < 150) {
                continue;
            }
            String src = img.absUrl("src");
            if (src.isEmpty() || src.startsWith("data:")) {
                src = img.absUrl("data-src");
            }
            if (!src.isEmpty()) {
                urls.add(src);
            }
        }
        List<URI> out = new ArrayList<>();
        for (String u : urls) {
            String l = u.toLowerCase(Locale.ROOT);
            if (u.isBlank() || l.startsWith("data:") || l.matches(".*\\.(svg|gif|ico)(\\?.*)?$")
                    || l.matches(".*(logo|icon|avatar|sprite|pixel|placeholder|blank).*")) {
                continue;
            }
            try {
                URI x = URI.create(u.trim().replace(" ", "%20"));
                if (("https".equals(x.getScheme()) || "http".equals(x.getScheme())) && x.getHost() != null) {
                    out.add(x);
                }
            } catch (IllegalArgumentException e) {
                // 地址写错了：跳过
            }
        }
        return out;
    }

    private static Integer size(String v) {
        try {
            return v == null || v.isBlank() ? null : Integer.parseInt(v.replace("px", "").trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
