package com.basira.source.adapter.rss;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class RssAdapterTest {

    @Test
    void parsesAtomEntries() throws Exception {
        String atom = """
                <?xml version="1.0" encoding="utf-8"?>
                <feed xmlns="http://www.w3.org/2005/Atom" xml:lang="ar">
                  <title>Feed</title>
                  <entry>
                    <id>urn:uuid:1</id>
                    <title type="html">عنوان &lt;b&gt;الخبر&lt;/b&gt;</title>
                    <link rel="self" href="https://x.example/self"/>
                    <link rel="alternate" href="https://x.example/a/1"/>
                    <updated>2026-12-15T08:00:00+03:00</updated>
                    <author><name>مراسل</name></author>
                    <content type="xhtml"><div xmlns="http://www.w3.org/1999/xhtml"><p>نص</p></div></content>
                  </entry>
                </feed>""";
        List<ObjectNode> items = RssAdapter.parse(atom.getBytes(StandardCharsets.UTF_8));
        assertThat(items).hasSize(1);
        ObjectNode e = items.get(0);
        assertThat(e.path("id").asText()).isEqualTo("urn:uuid:1");
        assertThat(e.path("link").asText()).isEqualTo("https://x.example/a/1");
        assertThat(e.path("author").asText()).isEqualTo("مراسل");
        assertThat(e.path("language").asText()).isEqualTo("ar");
        assertThat(e.path("content").asText()).contains("نص");
        assertThat(RssAdapter.parseDate(e.path("published").asText())).isEqualTo(Instant.parse("2026-12-15T05:00:00Z"));
    }

    @Test
    void mediaContentIsNotTakenAsBody() throws Exception {
        String rss = """
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0" xmlns:media="http://search.yahoo.com/mrss/" xmlns:content="http://purl.org/rss/1.0/modules/content/">
                  <channel><title>Sky</title>
                    <item>
                      <title>Port reopens</title>
                      <link>https://news.example/1</link>
                      <description>Ships resumed calls on Monday.</description>
                      <media:content url="https://img.example/1.jpg" medium="image"/>
                      <media:thumbnail url="https://img.example/1s.jpg"/>
                    </item>
                    <item>
                      <title>Full text</title>
                      <link>https://news.example/2</link>
                      <description>Short.</description>
                      <content:encoded><![CDATA[<p>The full article.</p>]]></content:encoded>
                    </item>
                  </channel>
                </rss>""";
        List<ObjectNode> items = RssAdapter.parse(rss.getBytes(StandardCharsets.UTF_8));
        assertThat(items).hasSize(2);
        assertThat(items.get(0).has("content")).isFalse();
        assertThat(items.get(0).path("summary").asText()).isEqualTo("Ships resumed calls on Monday.");
        assertThat(items.get(1).path("content").asText()).contains("The full article.");
    }

    @Test
    void rejectsExternalEntitiesAndNonFeeds() {
        String xxe = """
                <?xml version="1.0"?>
                <!DOCTYPE rss [<!ENTITY x SYSTEM "file:///etc/passwd">]>
                <rss><channel><item><title>&x;</title></item></channel></rss>""";
        assertThatThrownBy(() -> RssAdapter.parse(xxe.getBytes(StandardCharsets.UTF_8))).isNotNull();
        assertThatThrownBy(() -> RssAdapter.parse("<html><body>hi</body></html>".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesCommonDateFormats() {
        assertThat(RssAdapter.parseDate("Mon, 14 Dec 2026 06:00:00 GMT")).isEqualTo(Instant.parse("2026-12-14T06:00:00Z"));
        assertThat(RssAdapter.parseDate("Mon, 14 Dec 2026 06:00:00 +0300")).isEqualTo(Instant.parse("2026-12-14T03:00:00Z"));
        assertThat(RssAdapter.parseDate("2026-12-14T06:00:00Z")).isEqualTo(Instant.parse("2026-12-14T06:00:00Z"));
        assertThat(RssAdapter.parseDate("yesterday")).isNull();
    }

    @Test
    void articleTextIsTakenFromStructuredDataThenArticleThenDensestBlock() {
        java.net.URI base = java.net.URI.create("https://news.example/2026/a1");
        String para = "The convoy crossed the northern checkpoint early on Monday, witnesses said, heading east along the coast. ";
        // 1. JSON-LD 的 articleBody（在 @graph 中）
        String ld = "<html><head><meta property=\"og:image\" content=\"/img/lead.jpg\">"
                + "<script type=\"application/ld+json\">{\"@graph\":[{\"@type\":\"WebPage\"},{\"@type\":\"NewsArticle\",\"articleBody\":\""
                + para + "\\n" + para + "\"}]}</script></head><body><p>teaser</p></body></html>";
        ArticlePage.Article a = ArticlePage.parse(ld, base);
        assertThat(a.via()).isEqualTo("jsonld");
        assertThat(a.text().split("\n\n")).hasSize(2);
        assertThat(a.images()).containsExactly(java.net.URI.create("https://news.example/img/lead.jpg"));
        // 2. <article> 中的段落；导航、图注、脚本、页脚不算；图标、小图不要
        String art = "<html><body><nav><p>" + para + "Menu</p></nav><article><h2>Background</h2><p>" + para + "</p>"
                + "<figure><img src=\"/img/photo.jpg\" width=\"800\"><figcaption>Caption text</figcaption></figure>"
                + "<img src=\"/img/logo.png\"><img src=\"/img/thumb.jpg\" width=\"120\"><img src=\"/img/x.svg\">"
                + "<ul><li><p>" + para + "</p></li></ul><script>var x = 1;</script></article><footer><p>Copyright</p></footer></body></html>";
        ArticlePage.Article b = ArticlePage.parse(art, base);
        assertThat(b.via()).isEqualTo("article");
        assertThat(b.text()).startsWith("Background\n\nThe convoy").doesNotContain("Menu", "Caption", "Copyright", "var x");
        assertThat(b.text().split("\n\n")).hasSize(3);   // 列表项中的段落只算一次
        assertThat(b.images()).containsExactly(java.net.URI.create("https://news.example/img/photo.jpg"));
        // 3. 没有 article：段落最多的容器
        String dense = "<html><body><div class=\"side\"><p>Short.</p></div><div class=\"main\"><p>" + para + "</p><p>" + para
                + "</p></div></body></html>";
        ArticlePage.Article c = ArticlePage.parse(dense, base);
        assertThat(c.via()).isEqualTo("density");
        assertThat(c.text()).doesNotContain("Short.");
        // 没有像样的正文（付费墙）
        assertThat(ArticlePage.parse("<html><body><p>Subscribe to read.</p></body></html>", base).text()).isNull();
        // 编码：响应头没有时看 meta
        assertThat(RssAdapter.charset("text/html", "<meta charset=\"windows-1256\">".getBytes(StandardCharsets.US_ASCII)).name())
                .isEqualTo("windows-1256");
        assertThat(RssAdapter.charset("text/html; charset=UTF-8", new byte[0])).isEqualTo(StandardCharsets.UTF_8);
    }
}
