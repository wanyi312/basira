package com.basira.source;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.security.SessionRevocationChecker;
import com.basira.sdk.security.SnapshotPermissionResolver;
import com.basira.sdk.test.TestPostgres;
import com.basira.source.collect.Collector;
import com.basira.source.collect.FetchRunner;
import com.basira.source.collect.LeaseManager;
import com.basira.source.collect.SourceRecord;
import com.basira.source.collect.SourceRepository;
import com.basira.source.config.SourceProperties;
import com.basira.source.track.MemoryTrackSink;
import com.basira.source.track.TrackPipeline;
import com.basira.source.track.TrackSink;
import com.basira.source.upload.MediaProbe;
import com.basira.source.upload.UploadService;
import com.basira.source.upload.VirusScanner;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 端到端：真实启动服务，数据库以普通账号连接（行级安全生效）；账号权限服务、数据/知识服务、对象存储、外部信源由
 * {@link StubServices} 模拟。对应《信源服务详细设计》第 10 章。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(SourceFlowTest.Beans.class)
class SourceFlowTest {

    static final String DB = TestPostgres.createDatabase("source");
    static final RSAKey KEY;
    static final StubServices STUB;
    static final MutableClock CLOCK = new MutableClock();
    static final AtomicBoolean SCANNER_DOWN = new AtomicBoolean();
    static final java.nio.file.Path CREDENTIALS;

    static {
        try {
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
            STUB = new StubServices(KEY);
            CREDENTIALS = java.nio.file.Files.createTempDirectory("src-cred");
            java.nio.file.Files.writeString(CREDENTIALS.resolve("aisstream-key"), "test-ais-key\n");
            java.nio.file.Files.writeString(CREDENTIALS.resolve("aishub-user"), "hubuser");
            java.nio.file.Files.writeString(CREDENTIALS.resolve("apify-token"), "apify-secret");
            java.nio.file.Files.writeString(CREDENTIALS.resolve("xunfei"), "{\"api_key\": \"xf-key\", \"api_secret\": \"xf-secret\"}");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    @TestConfiguration
    static class Beans {
        @Bean
        @Primary
        Clock testClock() {
            return CLOCK;
        }

        @Bean
        SessionRevocationChecker testRevocation() {
            return sid -> false;
        }

        /** 音频时长：文件中写着 "DUR=<毫秒>" 时返回该值，否则视为损坏。 */
        @Bean
        @Primary
        MediaProbe testMediaProbe() {
            return url -> {
                String s = new String(STUB.blobs.getOrDefault(url.getPath().substring("/blob/".length()), new byte[0]),
                        StandardCharsets.ISO_8859_1);
                int i = s.indexOf("DUR=");
                return i < 0 ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(s.substring(i + 4).split("\\D")[0]));
            };
        }

        /** 病毒扫描：内容含 EICAR 测试串时报毒；SCANNER_DOWN 时不可用。 */
        @Bean
        @Primary
        VirusScanner testScanner() {
            return in -> {
                if (SCANNER_DOWN.get()) {
                    throw new IOException("clamd down");
                }
                String s = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
                return s.contains("EICAR-STANDARD-ANTIVIRUS-TEST-FILE") ? "Eicar-Test-Signature" : null;
            };
        }
    }

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> TestPostgres.jdbcUrl(DB));
        r.add("spring.datasource.username", () -> TestPostgres.APP_USER);
        r.add("spring.datasource.password", () -> TestPostgres.APP_PASSWORD);
        r.add("spring.flyway.url", () -> TestPostgres.jdbcUrl(DB));
        r.add("spring.flyway.user", () -> TestPostgres.OWNER_USER);
        r.add("spring.flyway.password", () -> TestPostgres.OWNER_PASSWORD);
        r.add("spring.flyway.placeholders.app_role", () -> TestPostgres.APP_USER);
        r.add("basira.iam.base-uri", STUB::uri);
        r.add("source.data-uri", STUB::uri);
        r.add("source.egress.credentials-dir", CREDENTIALS::toString);
        r.add("source.situation.feed-url", () -> STUB.uri() + "/ext/sb/");
        r.add("source.situation.feed-admin-key", () -> "sb-admin");
        r.add("source.situation.feed-layers.flights", () -> "true");
        r.add("source.situation.feed-layers.cctv", () -> "false");
        r.add("source.situation.feed-sync-interval", () -> "1h");
        r.add("source.situation.live-cache-ttl", () -> "1h");
        r.add("source.situation.tile-url", () -> STUB.uri() + "/ext/tiles/{z}/{x}/{y}.png");
        r.add("source.situation.glyph-url", () -> STUB.uri() + "/ext/fonts/{fontstack}/{range}.pbf");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired FetchRunner runner;
    @Autowired SourceRepository repo;
    @Autowired Collector collector;
    @Autowired LeaseManager leases;
    @Autowired TrackPipeline tracks;
    @Autowired TrackSink sink;
    @Autowired UploadService uploads;
    @Autowired SourceProperties props;
    @Autowired SnapshotPermissionResolver permissions;
    @Autowired com.basira.source.situation.SituationService situation;

    final JdbcTemplate admin = new JdbcTemplate(TestPostgres.adminDataSource(DB));

    @BeforeAll
    void init() throws Exception {
        for (int i = 0; i < 100 && permissions.version() == 0; i++) {
            Thread.sleep(100);
        }
        assertThat(permissions.version()).isEqualTo(1);
    }

    @BeforeEach
    void reset() {
        STUB.extRequests.clear();
        STUB.dataDown = false;
        SCANNER_DOWN.set(false);
        CLOCK.set(null);
        ((MemoryTrackSink) sink).batches.clear();
    }

    @AfterAll
    void stop() {
        STUB.server.stop(0);
    }

    // ---------- 工具 ----------

    static String token(String sub, String org, String role) {
        Instant now = CLOCK.instant();
        Map<String, Object> c = new HashMap<>();
        boolean platform = "PLATFORM".equals(org);
        c.put("iss", "basira-iam");
        c.put("sub", sub);
        c.put("jti", "J-" + System.nanoTime());
        c.put("sid", "SES-" + sub);
        c.put("acct_type", platform ? "PLATFORM" : "ORG");
        c.put("org_id", org);
        c.put("org_type", platform ? "PLATFORM" : "TENANT");
        c.put("roles", List.of(platform ? "ROLE-" + role : org + ":" + role));
        c.put("authz_ver", 1);
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plusSeconds(3600)));
        return new TokenSigner(KEY).sign(c);
    }

    static final String SYS = token("P-SYS", "PLATFORM", "SYS_ADMIN");
    static final String A_M1 = token("A-M1", "ORG-A", "MEMBER");
    static final String A_M2 = token("A-M2", "ORG-A", "MEMBER");
    static final String A_ADMIN = token("A-ADMIN", "ORG-A", "ORG_ADMIN");
    static final String B_M1 = token("B-M1", "ORG-B", "MEMBER");

    JsonNode call(MockHttpServletRequestBuilder req, String token, Object body, int status) throws Exception {
        req.header("Authorization", "Bearer " + token).header("Idempotency-Key", "K-" + System.nanoTime());
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        }
        MvcResult r = mvc.perform(req).andReturn();
        String s = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getResponse().getStatus()).as(s).isEqualTo(status);
        return s.isEmpty() ? null : json.readTree(s);
    }

    JsonNode data(MockHttpServletRequestBuilder req, String token, Object body) throws Exception {
        return call(req, token, body, 200).path("data");
    }

    String createSource(Map<String, Object> body) throws Exception {
        return data(post("/admin/sources"), SYS, body).path("id").asText();
    }

    Map<String, Object> rssSource(String id, String path) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", id);
        b.put("type", "news");
        b.put("adapter", "rss");
        b.put("name", "新闻 " + id);
        b.put("config", Map.of("url", STUB.uri() + path, "language", "en"));
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 300);
        b.put("default_reliability", "B");
        return b;
    }

    SourceRecord source(String id) {
        return repo.find(id).orElseThrow();
    }

    FetchRunner.Summary run(String id) {
        return runner.run(source(id), "test-a");
    }

    List<JsonNode> events(String type) {
        return admin.queryForList("SELECT payload::text FROM sdk_outbox WHERE payload->>'type' = ? ORDER BY id", String.class, type)
                .stream().map(s -> {
                    try {
                        return json.readTree(s);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }).toList();
    }

    static String rss(String... items) {
        return "<?xml version=\"1.0\"?><rss version=\"2.0\" xmlns:content=\"http://purl.org/rss/1.0/modules/content/\">"
                + "<channel><title>T</title><language>en-us</language>" + String.join("", items) + "</channel></rss>";
    }

    static String item(String guid, String title, String body, String pubDate) {
        return "<item><guid>" + guid + "</guid><title>" + title + "</title><link>https://news.example/" + guid + "</link>"
                + "<description><![CDATA[<p>" + body + "</p><script>alert(1)</script>]]></description>"
                + "<pubDate>" + pubDate + "</pubDate></item>";
    }

    /** 当前时间往前若干分钟，RFC 822 格式（订阅源中的写法）。 */
    static String ago(int minutes) {
        return java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(
                CLOCK.instant().minusSeconds(minutes * 60L).truncatedTo(java.time.temporal.ChronoUnit.SECONDS).atZone(ZoneOffset.UTC));
    }

    static String rfc(Instant base, int minutesAgo) {
        return java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(base.minusSeconds(minutesAgo * 60L).atZone(ZoneOffset.UTC));
    }

    static Instant agoInstant(int minutes) {
        return CLOCK.instant().minusSeconds(minutes * 60L).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    }

    static final String LONG = "Officials confirmed that the convoy crossed the northern checkpoint early on Monday morning, "
            + "according to three independent witnesses who spoke to reporters at the scene. The vehicles were heading east "
            + "towards the coastal road and were escorted by unmarked cars, the witnesses said.";

    // ---------- 新闻：采集、去重、检查点、健康 ----------

    @Test
    void newsIsCollectedOnceWithNearDuplicatesMarked() throws Exception {
        // 时间只取一次：分别计算“60 秒前”等可能跨过秒的边界，检查点比较和断言随之偶发失败
        Instant base = agoInstant(0);
        String feed = rss(
                item("a1", "Convoy crosses checkpoint", LONG, rfc(base, 60)),
                item("a2", "Convoy crosses checkpoint", LONG, rfc(base, 55)),
                item("a3", "Convoy crosses the checkpoint", LONG.replace("three", "several"), rfc(base, 30)));
        STUB.ext.put("/ext/news1", req -> "\"v1\"".equals(req.headers().get("if-none-match"))
                ? new StubServices.Feed(304, Map.of(), new byte[0])
                : new StubServices.Feed(200, Map.of("Content-Type", "application/rss+xml", "ETag", "\"v1\""),
                        feed.getBytes(StandardCharsets.UTF_8)));
        String id = createSource(rssSource("NEWS-1", "/ext/news1"));
        assertThat(source(id).status()).isEqualTo("UNKNOWN");

        FetchRunner.Summary s = run(id);
        assertThat(s.outcome()).isEqualTo("SUCCESS");
        assertThat(s.fetched()).isEqualTo(3);
        assertThat(s.newItems()).isEqualTo(2);    // a1 新；a3 近似重复，入库并标记
        assertThat(s.duplicates()).isEqualTo(1);  // a2 与 a1 内容完全相同
        List<StubServices.Asset> assets = STUB.assetsOf(id);
        assertThat(assets).hasSize(2);
        JsonNode first = assets.get(0).body();
        assertThat(assets.get(0).orgId()).isEqualTo("PUBLIC");
        assertThat(first.path("source_type").asText()).isEqualTo("news");
        assertThat(first.path("classification").asText()).isEqualTo("UNCLASSIFIED");
        assertThat(first.path("language").asText()).isEqualTo("en");
        assertThat(first.path("captured_at").asText()).isEqualTo(base.minusSeconds(3600).toString());
        assertThat(first.path("metadata").path("source_reliability").asText()).isEqualTo("B");
        assertThat(first.path("metadata").path("summary").asText()).isNotBlank().doesNotContain("<");
        assertThat(assets.get(1).body().path("metadata").path("near_duplicate_of").asText()).isEqualTo(assets.get(0).id());
        // 原始内容已上传，脚本已清除，素材已确认
        String raw = new String(STUB.blobs.get(assets.get(0).id()), StandardCharsets.UTF_8);
        assertThat(raw).contains("three independent witnesses").doesNotContain("alert(1)\",\"captured");
        assertThat(json.readTree(raw).path("body").asText()).doesNotContain("<p>", "alert(1)");
        assertThat(STUB.completed).containsKeys(assets.get(0).id(), assets.get(1).id());

        // 健康：UNKNOWN → ONLINE，发出事件
        assertThat(source(id).status()).isEqualTo("ONLINE");
        assertThat(events("source.health-changed")).anySatisfy(e -> {
            assertThat(e.path("data").path("source_id").asText()).isEqualTo(id);
            assertThat(e.path("data").path("status").asText()).isEqualTo("ONLINE");
            assertThat(e.path("org_id").asText()).isEqualTo("PUBLIC");
        });

        // 第二轮：条件请求命中 304，什么都不入库
        FetchRunner.Summary again = run(id);
        assertThat(again.fetched()).isZero();
        assertThat(STUB.extRequests.get(STUB.extRequests.size() - 1).headers()).containsEntry("if-none-match", "\"v1\"");

        // 订阅源更新：早于检查点的旧条目跳过，重复内容不再入库
        Instant fresh = base.minusSeconds(300);
        String feed2 = rss(item("a4", "New item", "Fresh text about something else entirely.",
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(fresh.atZone(ZoneOffset.UTC))),
                item("a3", "Convoy crosses the checkpoint", LONG.replace("three", "several"), rfc(base, 30)), // 等于检查点，重复
                item("a1", "Convoy crosses checkpoint", LONG, rfc(base, 60)),                                  // 早于检查点
                item("old", "Old item", "Published long ago and never collected.", rfc(base, 600)));
        STUB.ext.put("/ext/news1", req -> new StubServices.Feed(200, Map.of("ETag", "\"v2\""), feed2.getBytes(StandardCharsets.UTF_8)));
        FetchRunner.Summary third = run(id);
        assertThat(third.fetched()).isEqualTo(2); // a1、old 早于检查点
        assertThat(third.newItems()).isEqualTo(1);
        assertThat(third.duplicates()).isEqualTo(1);
        assertThat(STUB.assetsOf(id)).hasSize(3);
        assertThat(repo.checkpoints(id).get("-")).containsEntry("etag", "\"v2\"")
                .containsEntry("latest_published", fresh.toString());
        // 采集记录
        JsonNode runs = data(get("/admin/sources/" + id + "/runs"), SYS, null);
        assertThat(runs.size()).isEqualTo(3);
        assertThat(runs.get(0).path("new_items").asInt()).isEqualTo(1);
    }

    @Test
    void newsArticlesAreFetchedInFullWithPhotosOnlyForNewItems() throws Exception {
        String page = "<html><head><meta property=\"og:image\" content=\"" + STUB.uri() + "/ext/img/lead.jpg\"></head><body>"
                + "<nav><p>Home | World</p></nav><article><p>" + LONG + "</p><p>The second paragraph adds detail from the port.</p>"
                + "<img src=\"" + STUB.uri() + "/ext/img/small.jpg\" width=\"400\"><img src=\"https://cdn.other.example/p.jpg\" width=\"600\">"
                + "</article></body></html>";
        STUB.ext.put("/ext/article/f1", req -> StubServices.Feed.ok("text/html; charset=utf-8", page));
        STUB.ext.put("/ext/article/f2", req -> new StubServices.Feed(404, Map.of(), new byte[0]));
        java.awt.image.BufferedImage noise = new java.awt.image.BufferedImage(400, 300, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.util.Random rnd = new java.util.Random(7);
        for (int x = 0; x < 400; x++) {
            for (int y = 0; y < 300; y++) {
                noise.setRGB(x, y, rnd.nextInt());
            }
        }
        java.io.ByteArrayOutputStream jpg = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(noise, "jpg", jpg);
        STUB.ext.put("/ext/img/lead.jpg", req -> new StubServices.Feed(200, Map.of("Content-Type", "image/jpeg"), jpg.toByteArray()));
        STUB.ext.put("/ext/img/small.jpg", req -> new StubServices.Feed(200, Map.of("Content-Type", "image/jpeg"), new byte[500]));
        String linked = "<item><guid>f1</guid><title>Port convoy</title><link>" + STUB.uri() + "/ext/article/f1</link>"
                + "<description>Short teaser.</description><pubDate>" + ago(20) + "</pubDate></item>";
        String gone = "<item><guid>f2</guid><title>Gone story</title><link>" + STUB.uri() + "/ext/article/f2</link>"
                + "<description>Only the teaser survives.</description><pubDate>" + ago(10) + "</pubDate></item>";
        STUB.ext.put("/ext/news-full", req -> StubServices.Feed.ok("application/rss+xml", rss(linked, gone)));
        String id = createSource(rssSource("NEWS-FULL", "/ext/news-full"));
        assertThat(run(id).newItems()).isEqualTo(2);

        List<StubServices.Asset> assets = STUB.assetsOf(id);
        JsonNode full = json.readTree(STUB.blobs.get(assets.get(0).id()));
        // 正文为原网页的全文，段落之间空行；导航不算
        assertThat(full.path("body").asText()).startsWith("Officials confirmed").contains("\n\nThe second paragraph").doesNotContain("Home | World");
        assertThat(assets.get(0).body().path("metadata").path("summary").asText()).startsWith("Officials confirmed");
        JsonNode article = full.path("raw").path("article");
        assertThat(article.path("status").asText()).isEqualTo("OK");
        assertThat(article.path("text_via").asText()).isEqualTo("article");
        assertThat(article.path("html").asText()).contains("<nav>");
        // 配图：太小的不要，未登记出口域名的记下原因
        assertThat(article.path("images")).hasSize(1);
        assertThat(article.path("images").get(0).path("mime_type").asText()).isEqualTo("image/jpeg");
        assertThat(java.util.Base64.getDecoder().decode(article.path("images").get(0).path("data").asText())).isEqualTo(jpg.toByteArray());
        assertThat(article.path("images_skipped").toString()).contains("small.jpg", "cdn.other.example");
        // 原网页取不到：用订阅源中的内容，记下原因
        JsonNode teaser = json.readTree(STUB.blobs.get(assets.get(1).id()));
        assertThat(teaser.path("body").asText()).isEqualTo("Only the teaser survives.");
        assertThat(teaser.path("raw").path("article").path("status").asText()).isEqualTo("HTTP_ERROR");

        // 再次采集到同样的条目：重复，不再抓取原网页
        long before = STUB.extRequests.stream().filter(r -> r.path().startsWith("/ext/article/")).count();
        repo.saveCheckpoints(id, Map.of("-", Map.of()), CLOCK.instant());   // 清空检查点，两条都重新取到
        FetchRunner.Summary again = run(id);
        assertThat(again.duplicates()).isEqualTo(2);
        assertThat(STUB.extRequests.stream().filter(r -> r.path().startsWith("/ext/article/")).count()).isEqualTo(before);
    }

    @Test
    void failingSourceGoesOfflineWithoutFakeDataAndRecovers() throws Exception {
        AtomicBoolean down = new AtomicBoolean(true);
        STUB.ext.put("/ext/news-down", req -> down.get() ? new StubServices.Feed(500, Map.of(), "boom".getBytes())
                : StubServices.Feed.ok("application/rss+xml", rss(item("x1", "Back", "Service restored.", ago(1)))));
        Map<String, Object> down0 = rssSource("NEWS-DOWN", "/ext/news-down");
        down0.put("config", Map.of("url", STUB.uri() + "/ext/news-down", "language", "en",
                "display", Map.of("outlet", "BBC News", "region", "Europe", "category", "World", "color", "#B80000",
                        "secret_note", "x")));
        String id = createSource(down0);
        Instant before = CLOCK.instant();
        for (int i = 1; i <= 3; i++) {
            FetchRunner.Summary s = run(id);
            assertThat(s.outcome()).isEqualTo("FAILED");
            assertThat(s.error()).contains("HTTP 500");
        }
        SourceRecord s = source(id);
        assertThat(s.status()).isEqualTo("OFFLINE");
        assertThat(s.consecutiveFailures()).isEqualTo(3);
        assertThat(s.nextRunAt()).isAfter(before.plusSeconds(299)); // 退避，至少一个周期
        assertThat(s.statusDetail().path("last_error").asText()).contains("HTTP 500");
        assertThat(STUB.assetsOf(id)).isEmpty(); // 绝不产生模拟数据
        assertThat(events("source.health-changed")).anySatisfy(e -> {
            assertThat(e.path("data").path("source_id").asText()).isEqualTo(id);
            assertThat(e.path("data").path("status").asText()).isEqualTo("OFFLINE");
        });
        // 工作台看到离线状态
        JsonNode status = data(get("/sources/status"), A_M1, null);
        JsonNode mine = null;
        for (JsonNode n : status) {
            if (id.equals(n.path("id").asText())) {
                mine = n;
            }
        }
        assertThat(mine.path("status").asText()).isEqualTo("OFFLINE");
        assertThat(mine.has("config")).isFalse();
        assertThat(mine.path("enabled").asBoolean()).isTrue();
        assertThat(mine.path("display").path("outlet").asText()).isEqualTo("BBC News");
        assertThat(mine.path("display").path("color").asText()).isEqualTo("#B80000");
        assertThat(mine.path("display").has("secret_note")).isFalse();

        down.set(false);
        assertThat(run(id).outcome()).isEqualTo("SUCCESS");
        assertThat(source(id).status()).isEqualTo("ONLINE");
        assertThat(source(id).consecutiveFailures()).isZero();
    }

    @Test
    void egressIsLimitedToRegisteredDomains() throws Exception {
        Map<String, Object> bad = rssSource("NEWS-EGRESS", "/ext/news-x");
        bad.put("egress_domains", List.of("news.example"));
        JsonNode err = call(post("/admin/sources"), SYS, bad, 400);
        assertThat(err.path("message").asText()).contains("config.url:localhost");

        // 运行时：重定向到未登记的域名被拒绝
        STUB.ext.put("/ext/news-redirect", req -> new StubServices.Feed(302,
                Map.of("Location", "http://127.0.0.1:" + STUB.server.getAddress().getPort() + "/ext/elsewhere"), new byte[0]));
        String id = createSource(rssSource("NEWS-REDIR", "/ext/news-redirect"));
        FetchRunner.Summary s = run(id);
        assertThat(s.outcome()).isEqualTo("FAILED");
        assertThat(s.error()).contains("EgressDenied", "127.0.0.1");
        assertThat(STUB.extRequests).noneMatch(r -> r.path().equals("/ext/elsewhere"));
    }

    @Test
    void remoteRateLimitAndDailyCallLimitAreRespected() throws Exception {
        STUB.ext.put("/ext/news-429", req -> new StubServices.Feed(429, Map.of("Retry-After", "1200"), new byte[0]));
        String id = createSource(rssSource("NEWS-429", "/ext/news-429"));
        Instant t0 = CLOCK.instant();
        assertThat(run(id).outcome()).isEqualTo("FAILED");
        assertThat(source(id).nextRunAt()).isAfter(t0.plusSeconds(1190));

        STUB.ext.put("/ext/news-paid", req -> StubServices.Feed.ok("application/rss+xml", rss()));
        Map<String, Object> paid = rssSource("NEWS-PAID", "/ext/news-paid");
        paid.put("daily_call_limit", 1);
        String pid = createSource(paid);
        assertThat(run(pid).outcome()).isEqualTo("SUCCESS");
        assertThat(run(pid).outcome()).isEqualTo("SKIPPED");
        assertThat(run(pid).outcome()).isEqualTo("SKIPPED");
        assertThat(STUB.extRequests.stream().filter(r -> r.path().equals("/ext/news-paid")).count()).isEqualTo(1);
        assertThat(events("source.billing.limit-reached")).hasSize(1)
                .allSatisfy(e -> assertThat(e.path("data").path("source_name").asText()).isEqualTo("新闻 NEWS-PAID"));
    }

    // ---------- 航迹 ----------

    @Test
    void situationMapDataIsProxiedCachedAndValidated() throws Exception {
        java.util.concurrent.atomic.AtomicInteger liveCalls = new java.util.concurrent.atomic.AtomicInteger();
        STUB.ext.put("/ext/sb/api/live-data/fast", req -> {
            liveCalls.incrementAndGet();
            return "\"e1\"".equals(req.headers().get("if-none-match")) ? new StubServices.Feed(304, Map.of("ETag", "\"e1\""), new byte[0])
                    : new StubServices.Feed(200, Map.of("ETag", "\"e1\"", "Content-Type", "application/json"),
                    "{\"commercial_flights\":[{\"icao24\":\"4B1805\",\"lat\":25.2,\"lng\":55.3}]}".getBytes(StandardCharsets.UTF_8));
        });
        STUB.ext.put("/ext/sb/api/layers", req -> StubServices.Feed.ok("application/json", "{\"status\":\"ok\"}"));
        STUB.ext.put("/ext/tiles/3/5/3.png", req -> new StubServices.Feed(200, Map.of("Content-Type", "image/png"), new byte[] {(byte) 0x89, 'P', 'N', 'G'}));
        // 字形和 CARTO 一样按 gzip 压缩返回（Content-Encoding: gzip），转发前要解压
        java.io.ByteArrayOutputStream gz = new java.io.ByteArrayOutputStream();
        try (var z = new java.util.zip.GZIPOutputStream(gz)) {
            z.write(new byte[] {1, 2, 3});
        }
        byte[] glyphGz = gz.toByteArray();
        STUB.ext.put("/ext/fonts/Open Sans Regular/0-255.pbf", req -> new StubServices.Feed(200,
                Map.of("Content-Type", "application/x-protobuf", "Content-Encoding", "gzip"), glyphGz));

        // 配置：工作台据此决定显示什么
        JsonNode cfg = data(get("/situation/config"), B_M1, null);
        assertThat(cfg.path("feed").asBoolean()).isTrue();
        assertThat(cfg.path("tiles").asBoolean()).isTrue();
        assertThat(cfg.path("feed_layers")).extracting(JsonNode::asText).contains("flights", "ships_cargo").doesNotContain("cctv");
        // 没有工作台、上传或信源管理权限的账号不能读
        call(get("/situation/config"), A_ADMIN, null, 403);

        // 态势数据：视野范围取整后转给聚合服务；所有用户共用缓存，同一范围不重复请求
        var r = mvc.perform(get("/situation/live-data/fast").param("n", "26.13").param("s", "24.2").param("e", "56.01").param("w", "54.6")
                .header("Authorization", "Bearer " + A_M1)).andReturn().getResponse();
        assertThat(r.getStatus()).isEqualTo(200);
        assertThat(r.getContentAsString()).contains("4B1805");
        assertThat(r.getHeader("ETag")).isEqualTo("\"e1\"");
        assertThat(STUB.extRequests).filteredOn(q -> q.path().endsWith("/live-data/fast")).extracting(StubServices.Request::query)
                .containsExactly("n=26.5&s=24.0&e=56.5&w=54.5");
        var again = mvc.perform(get("/situation/live-data/fast").param("n", "26.2").param("s", "24.1").param("e", "56.2").param("w", "54.9")
                .header("Authorization", "Bearer " + B_M1).header("If-None-Match", "\"e1\"")).andReturn().getResponse();
        assertThat(again.getStatus()).isEqualTo(304);
        assertThat(liveCalls.get()).isEqualTo(1);
        call(get("/situation/live-data/other"), A_M1, null, 400);
        call(get("/situation/live-data/fast").param("n", "10").param("s", "20").param("e", "1").param("w", "0"), A_M1, null, 400);
        // 聚合服务不可用、又没有缓存：如实返回不可用
        call(get("/situation/live-data/slow"), A_M1, null, 503);

        // 图层设置只由本服务按配置下发，带管理密钥
        situation.syncLayers();
        var sync = STUB.extRequests.stream().filter(q -> q.path().endsWith("/api/layers")).reduce((a, b) -> b).orElseThrow();
        assertThat(sync.headers().get("x-admin-key")).isEqualTo("sb-admin");
        assertThat(json.readTree(sync.body()).path("layers").path("flights").asBoolean()).isTrue();
        assertThat(json.readTree(sync.body()).path("layers").path("cctv").asBoolean(true)).isFalse();

        // 底图瓦片、字体：校验范围，缓存后不再请求外部
        for (int i = 0; i < 2; i++) {
            var t = mvc.perform(get("/situation/tiles/3/5/3.png").header("Authorization", "Bearer " + A_M1)).andReturn().getResponse();
            assertThat(t.getStatus()).isEqualTo(200);
            assertThat(t.getContentType()).isEqualTo("image/png");
            assertThat(t.getHeader("Cache-Control")).contains("private");
        }
        assertThat(STUB.extRequests).filteredOn(q -> q.path().startsWith("/ext/tiles/")).hasSize(1);
        call(get("/situation/tiles/30/0/0.png"), A_M1, null, 400);
        call(get("/situation/tiles/3/8/0.png"), A_M1, null, 400);
        call(get("/situation/tiles/3/0/0.png"), A_M1, null, 400);   // 外部返回 404
        var g = mvc.perform(get("/situation/glyphs/Open Sans Regular/0-255.pbf").header("Authorization", "Bearer " + A_M1))
                .andReturn().getResponse();
        assertThat(g.getStatus()).isEqualTo(200);
        assertThat(g.getContentAsByteArray()).containsExactly(1, 2, 3);
        assertThat(g.getHeader("Content-Encoding")).isNull();
        call(get("/situation/glyphs/Open Sans Regular/1-256.pbf"), A_M1, null, 400);
    }

    @Test
    void adsbFallsBackBetweenEndpointsAndFiltersBadPoints() throws Exception {
        Instant now = CLOCK.instant();
        STUB.ext.put("/ext/readsb-down", req -> new StubServices.Feed(500, Map.of(), new byte[0]));
        // Shadowbroker：全球数据，高度为米；只保留采集区域内的点
        String sb = json.writeValueAsString(Map.of("tracks", List.of(
                Map.of("icao24", "4B1805", "callsign", "IRA6521 ", "lat", 25.25, "lng", 55.36, "alt", 1000, "speed_knots", 260,
                        "heading", 121, "squawk", "7500"),
                Map.of("icao24", "AAAAAA", "lat", 48.85, "lng", 2.35, "alt", 9000),          // 区域外
                Map.of("callsign", "NOHEX", "lat", 25.2, "lng", 55.3))));                    // 没有地址
        STUB.ext.put("/ext/shadowbroker", req -> StubServices.Feed.ok("application/json", sb));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", "ADSB-1");
        b.put("type", "adsb");
        b.put("adapter", "adsb");
        b.put("name", "空中航迹");
        b.put("config", Map.of("endpoints", List.of(
                Map.of("name", "readsb", "url", STUB.uri() + "/ext/readsb-down/{lat}/{lon}/{radius_nm}", "format", "readsb"),
                Map.of("name", "shadowbroker", "url", STUB.uri() + "/ext/shadowbroker", "format", "shadowbroker"))));
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 10);
        b.put("default_reliability", "C");
        String id = createSource(b);
        data(post("/admin/collection-areas"), SYS, Map.of("name", "迪拜", "center_lat", 25.2, "center_lng", 55.3,
                "radius_km", 100, "source_ids", List.of(id)));

        FetchRunner.Summary s = run(id);
        assertThat(s.outcome()).isEqualTo("SUCCESS");
        assertThat(s.fetched()).isEqualTo(2);   // 区域外的点在取数时已过滤
        assertThat(s.newItems()).isEqualTo(1);
        assertThat(s.rejected()).isEqualTo(1);  // 没有地址
        assertThat(source(id).statusDetail().path("active_endpoint").asText()).isEqualTo("shadowbroker");
        assertThat(source(id).statusDetail().path("failed_endpoints").get(0).asText()).isEqualTo("readsb");
        assertThat(STUB.extRequests).anyMatch(r -> r.path().equals("/ext/readsb-down/25.2000/55.3000/54"));
        tracks.flush();
        List<MemoryTrackSink.Batch> batches = ((MemoryTrackSink) sink).batches;
        assertThat(batches).hasSize(1);
        Map<String, Object> p = batches.get(0).points().get(0);
        assertThat(batches.get(0).trackKey()).isEqualTo("4b1805");
        assertThat(p).containsEntry("altitude_ft", 3281).containsEntry("speed_kt", 260.0).containsEntry("callsign", "IRA6521")
                .containsEntry("squawk", "7500").containsEntry("source", "adsb").containsEntry("source_id", id);
        assertThat(source(id).status()).isEqualTo("ONLINE");

        // readsb 格式：同一秒多个报告保留 nacp 最高的；速度超过物理上限的点丢弃；未来时间的点丢弃
        long ms = now.toEpochMilli();
        String readsb = json.writeValueAsString(Map.of("now", ms, "ac", List.of(
                Map.of("hex", "c0ffee", "lat", 25.0, "lon", 55.0, "alt_baro", 30000, "gs", 450, "track", 90, "nac_p", 7, "seen_pos", 0),
                Map.of("hex", "c0ffee", "lat", 25.0001, "lon", 55.0001, "alt_baro", 30000, "gs", 450, "nac_p", 10, "seen_pos", 0),
                Map.of("hex", "fa57ee", "lat", 25.1, "lon", 55.1, "alt_baro", "ground", "seen_pos", 1.5),
                Map.of("hex", "f00000", "lat", 25.1, "lon", 55.1, "seen_pos", -600))));
        STUB.ext.put("/ext/readsb/25.2000/55.3000/54", req -> StubServices.Feed.ok("application/json", readsb));
        Map<String, Object> b2 = new LinkedHashMap<>(b);
        b2.put("id", "ADSB-2");
        b2.put("config", Map.of("endpoints", List.of(
                Map.of("name", "adsb.lol", "url", STUB.uri() + "/ext/readsb/{lat}/{lon}/{radius_nm}", "format", "readsb"))));
        String id2 = createSource(b2);
        data(post("/admin/collection-areas"), SYS, Map.of("name", "迪拜2", "center_lat", 25.2, "center_lng", 55.3,
                "radius_km", 100, "source_ids", List.of(id2)));
        ((MemoryTrackSink) sink).batches.clear();
        FetchRunner.Summary s2 = run(id2);
        assertThat(s2.rejected()).isEqualTo(1); // 未来 10 分钟的点
        tracks.flush();
        Map<String, List<Map<String, Object>>> byKey = new HashMap<>();
        ((MemoryTrackSink) sink).batches.forEach(x -> byKey.put(x.trackKey(), x.points()));
        assertThat(byKey.get("c0ffee")).hasSize(1);
        assertThat(byKey.get("c0ffee").get(0)).containsEntry("nacp", 10);
        assertThat(byKey.get("fa57ee").get(0)).containsEntry("altitude_ft", 0)
                .containsEntry("ts", Instant.ofEpochMilli(ms).minusMillis(1500).toString());

        // 一分钟后同一架飞机出现在 1000 海里外：速度超过 1200 节，丢弃
        CLOCK.set(now.plusSeconds(60));
        String jump = json.writeValueAsString(Map.of("now", now.plusSeconds(60).toEpochMilli(), "ac", List.of(
                Map.of("hex", "c0ffee", "lat", 25.0, "lon", 73.0, "seen_pos", 0))));
        STUB.ext.put("/ext/readsb/25.2000/55.3000/54", req -> StubServices.Feed.ok("application/json", jump));
        assertThat(run(id2).rejected()).isEqualTo(1);
    }

    // ---------- 流式信源：AIS ----------

    @Autowired com.basira.source.collect.StreamRunner streams;

    static String aisPosition(String mmsi, double lat, double lng, Instant at) {
        String t = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS").withZone(ZoneOffset.UTC).format(at)
                + " +0000 UTC";
        return "{\"MessageType\":\"PositionReport\",\"MetaData\":{\"MMSI\":" + mmsi + ",\"ShipName\":\"SEA STAR@@@  \",\"latitude\":"
                + lat + ",\"longitude\":" + lng + ",\"time_utc\":\"" + t + "\"},\"Message\":{\"PositionReport\":{\"Cog\":87,"
                + "\"Latitude\":" + lat + ",\"Longitude\":" + lng + ",\"Sog\":12.3,\"TrueHeading\":511,\"PositionAccuracy\":true,"
                + "\"UserID\":" + mmsi + ",\"Valid\":true}}}";
    }

    static void until(java.util.function.BooleanSupplier cond, Runnable step) throws InterruptedException {
        for (int i = 0; i < 250; i++) {
            step.run();
            if (cond.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("condition not reached");
    }

    int runs(String id, String outcome) {
        return admin.queryForObject("SELECT count(*) FROM src_fetch_run WHERE source_id = ? AND outcome = ?", Integer.class, id, outcome);
    }

    @Test
    void adsbReadsOpenSkyFlightsFromSituationFeedByAreaBox() throws Exception {
        // 态势聚合服务 /api/live-data/fast：各类航班分列，同一架飞机可能同时出现在军用和重点跟踪中；按区域外接矩形查询后再按圆形筛选
        String feed = json.writeValueAsString(Map.of(
                "commercial_flights", List.of(
                        Map.of("icao24", "706065", "callsign", "KAC332", "lat", 25.5, "lng", 55.6, "alt", 8534.4, "speed_knots", 379.8,
                                "heading", 315.96, "source", "OpenSky"),
                        Map.of("icao24", "706066", "lat", 26.1, "lng", 56.2, "alt", 9000)),   // 矩形内、圆形外
                "military_flights", List.of(Map.of("icao24", "AE1234", "callsign", "RCH1", "lat", 25.0, "lng", 55.0, "alt", 6000)),
                "tracked_flights", List.of(Map.of("icao24", "ae1234", "callsign", "RCH1", "lat", 25.0, "lng", 55.0, "alt", 6000)),
                "ships", List.of(Map.of("mmsi", 1, "lat", 25.1, "lng", 55.1))));
        STUB.ext.put("/ext/feed-fast", req -> StubServices.Feed.ok("application/json", feed));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", "ADSB-FEED");
        b.put("type", "adsb");
        b.put("adapter", "adsb");
        b.put("name", "空中航迹（OpenSky）");
        b.put("config", Map.of("endpoints", List.of(
                Map.of("name", "opensky", "url", STUB.uri() + "/ext/feed-fast?s={s}&w={w}&n={n}&e={e}", "format", "shadowbroker"))));
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 10);
        b.put("default_reliability", "C");
        String id = createSource(b);
        data(post("/admin/collection-areas"), SYS, Map.of("name", "迪拜 OpenSky", "center_lat", 25.2, "center_lng", 55.3,
                "radius_km", 100, "source_ids", List.of(id)));

        FetchRunner.Summary s = run(id);
        assertThat(s.outcome()).isEqualTo("SUCCESS");
        assertThat(s.fetched()).isEqualTo(2);   // 重复的一架去重，圆形范围外的一架过滤，船只不算
        assertThat(source(id).statusDetail().path("active_endpoint").asText()).isEqualTo("opensky");
        assertThat(STUB.extRequests).anyMatch(r -> r.path().equals("/ext/feed-fast")
                && r.query().equals("s=24.3017&w=54.3072&n=26.0983&e=56.2928"));
        // 来源尚未刷新（位置没变）时再次采集不写点：否则一分钟的高度变化会被压进一个采集周期，下降率被放大
        tracks.flush();
        long before = ((MemoryTrackSink) sink).batches.stream().filter(x -> id.equals(x.points().get(0).get("source_id")))
                .mapToLong(x -> x.points().size()).sum();
        assertThat(run(id).outcome()).isEqualTo("SUCCESS");
        tracks.flush();
        assertThat(((MemoryTrackSink) sink).batches.stream().filter(x -> id.equals(x.points().get(0).get("source_id")))
                .mapToLong(x -> x.points().size()).sum()).isEqualTo(before);
        // 停用本信源，免得后台调度在其他用例运行时继续采集
        data(post("/admin/sources/" + id + "/disable"), SYS, Map.of());
        tracks.flush();
        List<MemoryTrackSink.Batch> mine = ((MemoryTrackSink) sink).batches.stream()
                .filter(x -> id.equals(x.points().get(0).get("source_id"))).toList();
        assertThat(mine).extracting(MemoryTrackSink.Batch::trackKey).containsOnly("706065", "ae1234");
        assertThat(mine.stream().filter(x -> x.trackKey().equals("706065")).findFirst().orElseThrow().points().get(0))
                .containsEntry("altitude_ft", 28000).containsEntry("callsign", "KAC332").containsEntry("source", "adsb");
        ((MemoryTrackSink) sink).batches.clear();
    }
    @Test
    void situationFeedGlobalTracksGoToRulesOnlyWithCategories() throws Exception {
        // 态势全球航迹：不限区域、取全部航班和有 MMSI 的船舶；按聚合服务的分类（并识别军机）标出类别；只交给规则判断，不保存
        String feed = json.writeValueAsString(Map.of(
                "commercial_flights", List.of(
                        Map.of("icao24", "4ca9f1", "callsign", "RYR12", "lat", 50.1, "lng", 4.2, "alt", 10000, "speed_knots", 420, "heading", 90),
                        Map.of("icao24", "ae5678", "callsign", "RCH871", "lat", 40.0, "lng", -75.0, "alt", 9000)),   // 美军地址段：军机
                "private_jets", List.of(Map.of("icao24", "a1b2c3", "lat", 33.0, "lng", -100.0, "alt", 12000)),
                // 聚合服务把缺失的高度填成 0：高速的当作高度未知，慢速（地面滑行）的保留 0
                "private_flights", List.of(Map.of("icao24", "851492", "lat", 25.0, "lng", 55.0, "alt", 0, "speed_knots", 342.7),
                        Map.of("icao24", "851493", "lat", 25.2, "lng", 55.3, "alt", 0, "speed_knots", 12)),
                "tracked_flights", List.of(Map.of("icao24", "ae5678", "callsign", "RCH871", "lat", 40.0, "lng", -75.0, "alt", 9000)),
                "ships", List.of(
                        Map.of("mmsi", 257396400, "name", "NORDIC STAR ", "type", "tanker", "lat", 59.9, "lng", 10.7, "sog", 12.5, "cog", 181,
                                "heading", 511),
                        Map.of("name", "USS Nimitz", "type", "carrier", "lat", 47.5, "lng", -122.6, "estimated", true))));
        STUB.ext.put("/ext/feed-global", req -> StubServices.Feed.ok("application/json", feed));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", "SITUATION-GLOBAL");
        b.put("type", "adsb");
        b.put("adapter", "adsb");
        b.put("name", "态势全球航迹");
        b.put("config", Map.of("ships", true, "archive", false, "endpoints", List.of(
                Map.of("name", "situation", "url", STUB.uri() + "/ext/feed-global", "format", "shadowbroker"))));
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 60);
        b.put("default_reliability", "C");
        String id = createSource(b);
        try {
            FetchRunner.Summary s = run(id);
            assertThat(s.outcome()).isEqualTo("SUCCESS");
            assertThat(s.fetched()).isEqualTo(6);   // 5 架飞机（重复的一架去重）+ 1 艘船（推算位置的不算）
            tracks.flush();
            Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
            ((MemoryTrackSink) sink).batches.stream().filter(x -> id.equals(x.points().get(0).get("source_id")))
                    .forEach(x -> byKey.put(x.trackKey(), x.points().get(0)));
            assertThat(byKey).containsOnlyKeys("4ca9f1", "ae5678", "a1b2c3", "851492", "851493", "257396400");
            assertThat(byKey.get("851492").get("altitude_ft")).isNull();
            assertThat(byKey.get("851493")).containsEntry("altitude_ft", 0);
            assertThat(byKey.get("4ca9f1")).containsEntry("category", "commercial").containsEntry("archive", false)
                    .containsEntry("track_kind", "AIR");
            assertThat(byKey.get("ae5678")).containsEntry("category", "military");
            assertThat(byKey.get("a1b2c3")).containsEntry("category", "business_jet");
            assertThat(byKey.get("257396400")).containsEntry("track_kind", "VESSEL").containsEntry("category", "tanker")
                    .containsEntry("callsign", "NORDIC STAR").containsEntry("heading_deg", 181.0).containsEntry("speed_kt", 12.5)
                    .containsEntry("archive", false);
        } finally {
            data(post("/admin/sources/" + id + "/disable"), SYS, Map.of());
            tracks.flush();
            ((MemoryTrackSink) sink).batches.clear();
        }
    }

    @Test
    void aisStreamReconnectsWithBackoffGoesOfflineAndRecovers() throws Exception {
        Instant t0 = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        CLOCK.set(t0);
        try (WsStub ws = new WsStub()) {
            ws.onMessage = (c, m) -> {
                c.send(aisPosition("211234567", 25.1, 55.2, CLOCK.instant().minusSeconds(2)));
                c.send(aisPosition("211234568", 91, 181, CLOCK.instant()));                       // 位置不可用
                c.send("{\"MessageType\":\"ShipStaticData\",\"MetaData\":{\"MMSI\":211234567},\"Message\":{}}"); // 静态信息
            };
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("id", "AIS-1");
            b.put("type", "ais");
            b.put("adapter", "aisstream");
            b.put("name", "海上航迹");
            b.put("config", Map.of("endpoint", ws.uri("/v0/stream")));
            b.put("credential_ref", "aisstream-key");
            b.put("egress_domains", List.of("localhost"));
            b.put("schedule_seconds", 30);
            b.put("default_reliability", "C");
            String id = createSource(b);
            assertThat(source(id).mode()).isEqualTo("STREAM");
            // 没有采集区域：拒绝订阅全球，如实记为失败
            collector.tick();
            until(() -> runs(id, "FAILED") == 1 && source(id).consecutiveFailures() == 1, () -> { });
            assertThat(admin.queryForObject("SELECT error FROM src_fetch_run WHERE source_id = ?", String.class, id))
                    .contains("No collection area");
            data(post("/admin/collection-areas"), SYS, Map.of("name", "霍尔木兹", "center_lat", 26.0, "center_lng", 56.0,
                    "radius_km", 150, "source_ids", List.of(id)));
            CLOCK.set(t0.plusSeconds(6));
            collector.tick();
            until(() -> streams.connected().contains(id) && ws.connections.size() == 1
                    && ws.connections.get(0).received.size() == 1, () -> { });
            JsonNode sub = json.readTree(ws.connections.get(0).received.get(0));
            assertThat(sub.path("APIKey").asText()).isEqualTo("test-ais-key");
            assertThat(sub.path("BoundingBoxes")).hasSize(1);
            assertThat(sub.path("BoundingBoxes").get(0).get(0).get(0).asDouble()).isLessThan(26.0);
            assertThat(sub.path("FilterMessageTypes").toString()).contains("PositionReport");
            until(() -> {
                tracks.flush();
                return !((MemoryTrackSink) sink).batches.isEmpty();
            }, () -> { });
            MemoryTrackSink.Batch batch = ((MemoryTrackSink) sink).batches.get(0);
            assertThat(batch.trackKey()).isEqualTo("211234567");
            assertThat(batch.points().get(0)).containsEntry("track_kind", "VESSEL").containsEntry("speed_kt", 12.3)
                    .containsEntry("heading_deg", 87.0).containsEntry("callsign", "SEA STAR").containsEntry("source", "ais")
                    .containsEntry("source_id", id);

            // 统计窗口（30 秒）：收到 3 条，新增 1，丢弃 1（静态信息不算丢弃）
            CLOCK.set(t0.plusSeconds(37));
            collector.tick();
            Map<String, Object> win = admin.queryForMap(
                    "SELECT fetched, new_items, rejected FROM src_fetch_run WHERE source_id = ? AND outcome = 'SUCCESS'", id);
            assertThat(win).containsEntry("fetched", 3).containsEntry("new_items", 1).containsEntry("rejected", 1);
            assertThat(source(id).status()).isEqualTo("ONLINE");
            assertThat(source(id).statusDetail().path("bounding_boxes").asInt()).isEqualTo(1);

            // 网络中断：记失败，5 秒后重连；对方拒绝连接时退避加倍，连续 3 次失败进入 OFFLINE
            ws.rejectStatus = 503;
            ws.connections.get(0).drop();
            until(() -> runs(id, "FAILED") == 2 && source(id).consecutiveFailures() == 1, collector::tick);
            assertThat(source(id).consecutiveFailures()).isEqualTo(1);
            assertThat(source(id).nextRunAt()).isEqualTo(t0.plusSeconds(42));
            CLOCK.set(t0.plusSeconds(43));
            until(() -> runs(id, "FAILED") == 3 && source(id).consecutiveFailures() == 2, collector::tick);
            assertThat(source(id).consecutiveFailures()).isEqualTo(2);
            assertThat(source(id).nextRunAt()).isEqualTo(t0.plusSeconds(53));
            CLOCK.set(t0.plusSeconds(54));
            until(() -> runs(id, "FAILED") == 4 && "OFFLINE".equals(source(id).status()), collector::tick);
            assertThat(source(id).status()).isEqualTo("OFFLINE");
            assertThat(events("source.health-changed")).anyMatch(e -> e.path("data").path("source_id").asText().equals(id)
                    && e.path("data").path("status").asText().equals("OFFLINE"));
            // 退避期内不重连
            collector.tick();
            Thread.sleep(100);
            assertThat(runs(id, "FAILED")).isEqualTo(4);

            // 恢复
            ws.rejectStatus = 0;
            CLOCK.set(t0.plusSeconds(75));
            collector.tick();
            until(() -> streams.connected().contains(id) && ws.connections.size() == 2, () -> { });
            CLOCK.set(t0.plusSeconds(106));
            collector.tick();
            // 恢复连接，但最近的错误率仍超过 30%：DEGRADED（与轮询信源相同的规则），不再是 OFFLINE
            assertThat(source(id).status()).isEqualTo("DEGRADED");
            assertThat(source(id).consecutiveFailures()).isZero();

            // 超过 5 分钟没有消息：主动断开重连
            CLOCK.set(t0.plusSeconds(106 + 301));
            collector.tick();
            until(() -> !streams.connected().contains(id), collector::tick);
            assertThat(admin.queryForObject("SELECT error FROM src_fetch_run WHERE source_id = ? ORDER BY finished_at DESC LIMIT 1",
                    String.class, id)).contains("No data for 300s");

            // 停用：关闭连接
            CLOCK.set(t0.plusSeconds(106 + 301 + 10));
            collector.tick();
            until(() -> streams.connected().contains(id), () -> { });
            admin.update("UPDATE src_source SET enabled = false, status = 'MAINTENANCE' WHERE id = ?", id);
            collector.tick();
            assertThat(streams.connected()).doesNotContain(id);
        } finally {
            streams.stopAll("test-a");
            leases.release("AIS-1", "test-a");
            CLOCK.set(null);
        }
    }

    @Test
    void aisHubIsPolledWithinCollectionAreas() throws Exception {
        Instant seen = Instant.now().minusSeconds(60).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String time = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneOffset.UTC).format(seen) + " GMT";
        String body = json.writeValueAsString(List.of(Map.of("ERROR", false, "RECORDS", 3), List.of(
                Map.of("MMSI", 211234569, "TIME", time, "LATITUDE", 26.1, "LONGITUDE", 56.1, "SOG", 8.5,
                        "COG", 120.0, "HEADING", 118, "NAME", "BLUE WAVE", "PAC", 1),
                Map.of("MMSI", 211234570, "TIME", time, "LATITUDE", 30.0, "LONGITUDE", 70.0),  // 区域外
                Map.of("MMSI", 123, "TIME", time, "LATITUDE", 26.0, "LONGITUDE", 56.0)))); // MMSI 无效
        STUB.ext.put("/ext/aishub", req -> StubServices.Feed.ok("application/json", body));
        try {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("id", "AISHUB-1");
            b.put("type", "ais");
            b.put("adapter", "aishub");
            b.put("name", "AISHub");
            b.put("config", Map.of("url", STUB.uri() + "/ext/aishub"));
            b.put("credential_ref", "aishub-user");
            b.put("egress_domains", List.of("localhost"));
            b.put("schedule_seconds", 60);
            b.put("default_reliability", "C");
            String id = createSource(b);
            data(post("/admin/collection-areas"), SYS, Map.of("name", "阿曼湾", "center_lat", 26.0, "center_lng", 56.0,
                    "radius_km", 100, "source_ids", List.of(id)));
            FetchRunner.Summary s = run(id);
            assertThat(s.outcome()).isEqualTo("SUCCESS");
            assertThat(s.fetched()).isEqualTo(2);
            assertThat(s.newItems()).isEqualTo(1);
            assertThat(s.rejected()).isEqualTo(1);
            assertThat(STUB.extRequests).anyMatch(r -> r.path().startsWith("/ext/aishub"));
            tracks.flush();
            Map<String, Object> p = ((MemoryTrackSink) sink).batches.stream().filter(x -> x.trackKey().equals("211234569"))
                    .findFirst().orElseThrow().points().get(0);
            assertThat(p).containsEntry("ts", seen.toString()).containsEntry("heading_deg", 118.0)
                    .containsEntry("callsign", "BLUE WAVE");
        } finally {
            CLOCK.set(null);
        }
    }

    // ---------- 社交媒体：Apify ----------

    @Test
    void socialPostsAreCollectedViaApifyWithCheckpointAndBillingErrors() throws Exception {
        Instant now = CLOCK.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        String twitterTime = java.time.format.DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss Z yyyy", java.util.Locale.ENGLISH)
                .withZone(ZoneOffset.UTC).format(now.minusSeconds(600));
        String tweets = json.writeValueAsString(List.of(
                Map.of("id", "1866000000000000001", "url", "https://x.com/CENTCOM/status/1866000000000000001",
                        "fullText", "Forces intercepted a drone over the Red Sea this morning.", "createdAt", twitterTime,
                        "author", Map.of("userName", "CENTCOM"), "lang", "en"),
                Map.of("id", "1866000000000000002", "fullText", "RT original", "isRetweet", true, "createdAt", twitterTime),
                Map.of("id", "1866000000000000003", "createdAt", twitterTime)));                // 没有正文
        STUB.ext.put("/ext/apify/v2/acts/apidojo~tweet-scraper/run-sync-get-dataset-items",
                req -> StubServices.Feed.ok("application/json", tweets));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", "X-CENTCOM");
        b.put("type", "osint");
        b.put("adapter", "apify");
        b.put("name", "X：CENTCOM");
        b.put("config", Map.of("platform", "x", "actor", "apidojo~tweet-scraper", "base_url", STUB.uri() + "/ext/apify",
                "input", Map.of("twitterHandles", List.of("CENTCOM"), "sort", "Latest"), "since_param", "start",
                "since_format", "date", "max_items", 50));
        b.put("credential_ref", "apify-token");
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 900);
        b.put("daily_call_limit", 2);
        b.put("default_reliability", "C");
        String id = createSource(b);
        // 配置校验
        Map<String, Object> bad = new LinkedHashMap<>(b);
        bad.put("id", "X-BAD");
        bad.put("config", Map.of("platform", "facebook", "actor", "../etc", "max_items", 5000));
        call(post("/admin/sources"), SYS, bad, 400);

        FetchRunner.Summary s = run(id);
        assertThat(s.outcome()).isEqualTo("SUCCESS");
        assertThat(s.fetched()).isEqualTo(3);
        assertThat(s.newItems()).isEqualTo(1);
        assertThat(s.rejected()).isEqualTo(1);      // 没有正文；转推不算错误
        StubServices.Request req = STUB.extRequests.stream().filter(r -> r.path().contains("tweet-scraper")).findFirst().orElseThrow();
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.headers().get("authorization")).isEqualTo("Bearer apify-secret");
        assertThat(req.query()).contains("timeout=120");
        JsonNode input = json.readTree(req.body());
        assertThat(input.path("maxItems").asInt()).isEqualTo(50);
        assertThat(input.path("start").asText()).isEqualTo(
                java.time.LocalDate.ofInstant(now.minusSeconds(86400), ZoneOffset.UTC).toString()); // 第一次往前 24 小时
        assertThat(input.path("twitterHandles").get(0).asText()).isEqualTo("CENTCOM");
        JsonNode asset = STUB.assets.values().stream().map(StubServices.Asset::body)
                .filter(a -> "X-CENTCOM".equals(a.path("source_id").asText())).findFirst().orElseThrow();
        assertThat(asset.path("source_type").asText()).isEqualTo("osint");
        assertThat(asset.path("title").asText()).startsWith("@CENTCOM: Forces intercepted");
        assertThat(asset.path("metadata").path("external_id").asText()).isEqualTo("x:1866000000000000001");
        assertThat(asset.path("captured_at").asText()).isEqualTo(now.minusSeconds(600).toString());
        assertThat(repo.checkpoints(id).get("-").get("since")).isEqualTo(now.minusSeconds(600).toString());

        // 第二轮：检查点日期传入；同一条帖文去重
        STUB.extRequests.clear();
        assertThat(run(id).duplicates()).isEqualTo(1);
        JsonNode input2 = json.readTree(STUB.extRequests.get(0).body());
        assertThat(input2.path("start").asText()).isEqualTo(java.time.LocalDate.ofInstant(now.minusSeconds(600), ZoneOffset.UTC).toString());

        // 每日调用上限（2 次）：第三轮跳过并告警，不调用 Apify
        STUB.extRequests.clear();
        assertThat(run(id).outcome()).isEqualTo("SKIPPED");
        assertThat(STUB.extRequests).isEmpty();
        assertThat(events("source.billing.limit-reached")).anyMatch(e -> e.path("data").path("source_id").asText().equals(id));

        // Apify 额度用完（402）：如实失败
        admin.update("UPDATE src_source SET daily_call_limit = NULL WHERE id = ?", id);
        STUB.ext.put("/ext/apify/v2/acts/apidojo~tweet-scraper/run-sync-get-dataset-items",
                rq -> new StubServices.Feed(402, Map.of("Content-Type", "application/json"),
                        "{\"error\":{\"message\":\"usage\"}}".getBytes(StandardCharsets.UTF_8)));
        FetchRunner.Summary f = run(id);
        assertThat(f.outcome()).isEqualTo("FAILED");
        assertThat(f.error()).contains("usage limit");
    }

    @Test
    void telegramChannelPostsGetStableIdsAndLinks() throws Exception {
        String posts = json.writeValueAsString(List.of(Map.of("messageId", 4711, "channelName", "@rybar", "text",
                "Обстановка в районе порта на утро.", "date", CLOCK.instant().minusSeconds(300).getEpochSecond())));
        STUB.ext.put("/ext/apify2/v2/acts/someone~telegram-scraper/run-sync-get-dataset-items",
                req -> StubServices.Feed.ok("application/json", posts));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", "TG-1");
        b.put("type", "osint");
        b.put("adapter", "apify");
        b.put("name", "Telegram");
        b.put("config", Map.of("platform", "telegram", "actor", "someone~telegram-scraper", "base_url", STUB.uri() + "/ext/apify2",
                "input", Map.of("channels", List.of("rybar")), "language", "ru"));
        b.put("credential_ref", "apify-token");
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 900);
        b.put("default_reliability", "D");
        String id = createSource(b);
        assertThat(run(id).newItems()).isEqualTo(1);
        JsonNode asset = STUB.assets.values().stream().map(StubServices.Asset::body)
                .filter(a -> id.equals(a.path("source_id").asText())).findFirst().orElseThrow();
        assertThat(asset.path("metadata").path("external_id").asText()).isEqualTo("telegram:rybar/4711");
        assertThat(asset.path("metadata").path("url").asText()).isEqualTo("https://t.me/rybar/4711");
        assertThat(asset.path("language").asText()).isEqualTo("ru");
    }

    // ---------- 按需搜索 ----------

    @Test
    void onDemandSearchStoresResultsInRequesterOrgWithQuotaAndPrivacy() throws Exception {
        String docs = """
                {"success": true, "data": {"documents": [
                  {"name": "Port closure announced", "summary": "s1", "content": "The port was closed on Monday.",
                   "url": "https://news.example/a", "published_date": "2026-12-15 08:00:00"},
                  {"name": "Second story", "content": "Another body.", "url": "https://news.example/b"},
                  {"name": "no url", "content": "x"}]}}""";
        STUB.ext.put("/ext/xf/search", req -> StubServices.Feed.ok("application/json", docs));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", "XF-SEARCH");
        b.put("type", "search");
        b.put("adapter", "xunfei");
        b.put("name", "讯飞搜索");
        b.put("config", Map.of("app_id", "app1", "base_url", STUB.uri() + "/ext/xf/search", "language", "ar"));
        b.put("credential_ref", "xunfei");
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 3600);
        b.put("default_reliability", "C");
        String id = createSource(b);
        assertThat(source(id).mode()).isEqualTo("ON_DEMAND");
        // 不会被定时采集
        STUB.extRequests.clear();
        collector.tick();
        assertThat(STUB.extRequests).isEmpty();

        assertThat(data(get("/search-sources"), A_M1, null)).extracting(n -> n.path("id").asText()).contains(id);
        JsonNode r = data(post("/searches"), A_M1, Map.of("source_id", id, "query", "port closure", "limit", 5));
        assertThat(r.path("status").asText()).isEqualTo("SUCCESS");
        assertThat(r.path("result_count").asInt()).isEqualTo(2);
        assertThat(r.path("new_count").asInt()).isEqualTo(2);
        assertThat(r.path("asset_ids")).hasSize(2);
        // 素材归发起组织，不是 PUBLIC
        String assetId = r.path("asset_ids").get(0).asText();
        assertThat(STUB.assets.get(assetId).orgId()).isEqualTo("ORG-A");
        assertThat(STUB.assets.get(assetId).body().path("source_type").asText()).isEqualTo("search");
        assertThat(STUB.assets.get(assetId).body().path("captured_at").asText()).isEqualTo("2026-12-15T08:00:00Z");
        // 签名参数在 URL 上，密钥本身不出现
        StubServices.Request sent = STUB.extRequests.get(STUB.extRequests.size() - 1);
        assertThat(sent.query()).contains("appId=app1").contains("pageSize=5").contains("authorization=").doesNotContain("xf-secret");
        String auth = new String(java.util.Base64.getDecoder().decode(java.net.URLDecoder.decode(
                sent.query().replaceAll(".*authorization=([^&]+).*", "$1"), java.nio.charset.StandardCharsets.UTF_8)));
        assertThat(auth).startsWith("api_key=\"xf-key\", algorithm=\"hmac-sha256\"");

        // 同样的搜索再来一次：结果重复，仍然返回已有素材
        JsonNode again = data(post("/searches"), A_M1, Map.of("source_id", id, "query", "port closure"));
        assertThat(again.path("new_count").asInt()).isZero();
        assertThat(again.path("asset_ids")).hasSize(2);

        // 记录：本人可见；同组织其他成员看不到；审核员能看全组织；其他组织看不到
        String sid = r.path("id").asText();
        assertThat(data(get("/searches/" + sid), A_M1, null).path("query").asText()).isEqualTo("port closure");
        call(get("/searches/" + sid), A_M2, null, 404);
        String reviewer = token("A-R1", "ORG-A", "REVIEWER");
        assertThat(data(get("/searches").param("all", "true"), reviewer, null)).hasSize(2);
        assertThat(data(get("/searches").param("all", "true"), A_M2, null)).isEmpty();
        call(get("/searches/" + sid), B_M1, null, 404);
        // 组织管理员没有发起搜索的权限
        call(post("/searches"), A_ADMIN, Map.of("query", "x"), 403);

        // 校验
        call(post("/searches"), A_M1, Map.of("query", " "), 400);
        call(post("/searches"), A_M1, Map.of("query", "x", "limit", 50), 400);

        // 外部服务失败：记录为失败，返回 503，不泄露细节
        STUB.ext.put("/ext/xf/search", req -> new StubServices.Feed(401, Map.of(), new byte[0]));
        JsonNode err = call(post("/searches"), A_M1, Map.of("source_id", id, "query", "fail"), 503);
        assertThat(err.toString()).doesNotContain("xf-key");
        List<JsonNode> mine = new java.util.ArrayList<>();
        data(get("/searches"), A_M1, null).forEach(mine::add);
        assertThat(mine.get(0).path("status").asText()).isEqualTo("FAILED");
        assertThat(mine.get(0).path("error").asText()).isEqualTo("IllegalStateException");
    }

    // ---------- 批量导入：gpsjam ----------

    @Test
    void gpsjamDaysAreImportedAsGeoLayerAndCatchUpAfterGaps() throws Exception {
        Instant now = Instant.parse("2026-12-16T06:00:00Z");
        java.time.LocalDate d1 = java.time.LocalDate.parse("2026-12-13");
        String csv = "hex,count_good_aircraft,count_bad_aircraft\n841f91dffffffff,80,20\n841f925ffffffff,5,1\nnot-a-hex,1,1\n";
        STUB.ext.put("/ext/gpsjam/2026-12-13-h3_4.csv", req -> StubServices.Feed.ok("text/csv", csv));
        STUB.ext.put("/ext/gpsjam/2026-12-14-h3_4.csv", req -> StubServices.Feed.ok("text/csv", csv));
        // 12-15 还没发布（默认 404）
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("id", "GPSJAM");
        b.put("type", "gnss");
        b.put("adapter", "gpsjam");
        b.put("name", "导航精度降级");
        b.put("config", Map.of("base_url", STUB.uri() + "/ext/gpsjam", "lookback_days", 3));
        b.put("egress_domains", List.of("localhost"));
        b.put("schedule_seconds", 3600);
        b.put("default_reliability", "B");
        String id = createSource(b);
        assertThat(source(id).mode()).isEqualTo("BATCH");
        CLOCK.set(now);
        try {
            FetchRunner.Summary s = run(id);
            assertThat(s.outcome()).isEqualTo("SUCCESS");
            assertThat(s.fetched()).isEqualTo(2);           // 两天
            assertThat(s.newItems()).isEqualTo(4);          // 每天 2 个有效格子
            JsonNode day = STUB.geoLayers.get("/geo-layers/gnss_degradation/days/2026-12-13|PUBLIC");
            assertThat(day.path("source_id").asText()).isEqualTo(id);
            assertThat(day.path("cells")).hasSize(2);
            JsonNode c0 = day.path("cells").get(0);
            assertThat(c0.path("h3").asText()).isEqualTo("841f91dffffffff");
            assertThat(c0.path("metrics").path("degraded_ratio").asDouble()).isEqualTo(0.2);
            assertThat(day.path("cells").get(1).path("metrics").path("degraded_ratio").isNull()).isTrue(); // 样本不足 20
            assertThat(repo.checkpoints(id).get("-").get("last_day")).isEqualTo("2026-12-14");
            assertThat(source(id).statusDetail().path("waiting_for").asText()).isEqualTo("2026-12-15");

            // 下一轮：12-15 发布了，从检查点之后继续
            STUB.ext.put("/ext/gpsjam/2026-12-15-h3_4.csv", req -> StubServices.Feed.ok("text/csv", csv));
            STUB.extRequests.clear();
            assertThat(run(id).fetched()).isEqualTo(1);
            assertThat(STUB.extRequests).extracting(StubServices.Request::path).containsExactly("/ext/gpsjam/2026-12-15-h3_4.csv");
            assertThat(repo.checkpoints(id).get("-").get("last_day")).isEqualTo("2026-12-15");

            // 数据服务不可用：本轮失败，检查点不前进，下一轮重新导入
            STUB.ext.put("/ext/gpsjam/2026-12-16-h3_4.csv", req -> StubServices.Feed.ok("text/csv", csv));
            CLOCK.set(now.plusSeconds(86400));
            STUB.dataDown = true;
            assertThat(run(id).outcome()).isEqualTo("FAILED");
            assertThat(repo.checkpoints(id).get("-").get("last_day")).isEqualTo("2026-12-15");
            STUB.dataDown = false;
            assertThat(run(id).outcome()).isEqualTo("SUCCESS");
            assertThat(repo.checkpoints(id).get("-").get("last_day")).isEqualTo("2026-12-16");

            // 文件格式变了：如实失败，不猜
            STUB.ext.put("/ext/gpsjam/2026-12-17-h3_4.csv", req -> StubServices.Feed.ok("text/csv", "cell,ok,ko\n"));
            CLOCK.set(now.plusSeconds(2 * 86400));
            FetchRunner.Summary f = run(id);
            assertThat(f.outcome()).isEqualTo("FAILED");
            assertThat(f.error()).contains("Unexpected gpsjam header");
        } finally {
            CLOCK.set(null);
        }
    }

    // ---------- 多实例 ----------

    @Test
    void eachSourceIsCollectedByOneInstanceAndTakenOverAfterFailure() throws Exception {
        STUB.ext.put("/ext/news-lease", req -> StubServices.Feed.ok("application/rss+xml", rss()));
        String id = createSource(rssSource("NEWS-LEASE", "/ext/news-lease"));
        SourceProperties.Collector other = new SourceProperties.Collector();
        other.setWorkerId("test-b");
        Collector b = new Collector(repo, ctxAdapters(), runner, leases, CLOCK, other);
        try {
            collector.tick();
            b.tick();
            collector.awaitIdle(Duration.ofSeconds(10));
            b.awaitIdle(Duration.ofSeconds(10));
            assertThat(collector.heldLeases()).contains(id);
            assertThat(b.heldLeases()).doesNotContain(id);
            assertThat(STUB.extRequests.stream().filter(r -> r.path().equals("/ext/news-lease")).count()).isEqualTo(1);
            List<String> workers = admin.queryForList("SELECT DISTINCT worker FROM src_fetch_run WHERE source_id = ?",
                    String.class, id);
            assertThat(workers).containsExactly("test-a");

            // 实例 A 停止续约（故障）：30 秒后 B 接管，从数据库中的调度状态继续
            CLOCK.set(CLOCK.instant().plusSeconds(31));
            repo.requestRun(id, CLOCK.instant());
            b.tick();
            b.awaitIdle(Duration.ofSeconds(10));
            assertThat(b.heldLeases()).contains(id);
            assertThat(admin.queryForList("SELECT worker FROM src_fetch_run WHERE source_id = ? ORDER BY started_at DESC LIMIT 1",
                    String.class, id)).containsExactly("test-b");
        } finally {
            b.stop();
            CLOCK.set(null);
            leases.release(id, "test-b");
        }
    }

    @Autowired com.basira.source.collect.AdapterRegistry adapterRegistry;

    com.basira.source.collect.AdapterRegistry ctxAdapters() {
        return adapterRegistry;
    }

    // ---------- 管理 ----------

    @Test
    void onlySystemAdminManagesSourcesAndChangesAreAudited() throws Exception {
        call(get("/admin/sources"), A_ADMIN, null, 403);
        call(post("/admin/sources"), A_M1, rssSource("NEWS-NOPE", "/ext/x"), 403);
        Map<String, Object> wrong = rssSource("NEWS-WRONG", "/ext/x");
        wrong.put("adapter", "adsb");
        assertThat(call(post("/admin/sources"), SYS, wrong, 400).path("message").asText()).contains("adsb");
        String id = createSource(rssSource("NEWS-ADM", "/ext/news-adm"));
        JsonNode s = data(get("/admin/sources/" + id), SYS, null);
        Map<String, Object> upd = rssSource(id, "/ext/news-adm2");
        upd.put("version", s.path("version").asInt());
        upd.put("name", "改名");
        assertThat(data(put("/admin/sources/" + id), SYS, upd).path("name").asText()).isEqualTo("改名");
        call(put("/admin/sources/" + id), SYS, upd, 409); // 版本已变化
        data(post("/admin/sources/" + id + "/disable"), SYS, null);
        assertThat(source(id).status()).isEqualTo("MAINTENANCE");
        call(post("/admin/sources/" + id + "/run"), SYS, null, 400);
        data(post("/admin/sources/" + id + "/enable"), SYS, null);
        assertThat(source(id).status()).isEqualTo("UNKNOWN");
        assertThat(events("source.health-changed")).anySatisfy(e ->
                assertThat(e.path("data").path("status").asText() + e.path("data").path("source_id").asText())
                        .isEqualTo("MAINTENANCE" + id));
        assertThat(admin.queryForList("SELECT payload->>'action' FROM sdk_outbox WHERE topic = 'audit.events' "
                + "AND payload->'object'->>'id' = ?", String.class, id))
                .contains("source.config:update", "source.config:disable", "source.config:enable");
        // 探测不改变状态
        STUB.ext.put("/ext/news-adm2", req -> StubServices.Feed.ok("application/rss+xml", rss()));
        assertThat(data(post("/admin/sources/" + id + "/probe"), SYS, null).path("ok").asBoolean()).isTrue();
        assertThat(source(id).status()).isEqualTo("UNKNOWN");
    }

    // ---------- 上传 ----------

    Map<String, Object> startBody(String name, long size, String classification) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("file_name", name);
        m.put("size_bytes", size);
        m.put("classification", classification);
        m.put("description", "测试");
        return m;
    }

    JsonNode uploadAndComplete(String token, String name, byte[] content, String classification) throws Exception {
        JsonNode st = data(post("/uploads"), token, startBody(name, content.length, classification));
        URI url = URI.create(st.path("upload_url").asText());
        STUB.blobs.put(url.getPath().substring("/blob/".length()), content);
        data(post("/uploads/" + st.path("upload_id").asText() + "/complete"), token, null);
        return st;
    }

    JsonNode awaitUpload(String token, String id) throws Exception {
        for (int i = 0; i < 100; i++) {
            JsonNode u = data(get("/uploads/" + id), token, null);
            if (!u.path("status").asText().equals("VALIDATING")) {
                return u;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Upload still validating");
    }

    static byte[] mp3(long durationMs, int size) {
        byte[] b = new byte[size];
        byte[] head = ("ID3\u0004\0\0\0\0\0\0DUR=" + durationMs + ";").getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(head, 0, b, 0, head.length);
        return b;
    }

    /** 评审 Z37：可以填原始采集时间；不填记为上传时刻并标“采集时间不详”；晚于当前时刻、格式不对的拒绝。 */
    @Test
    void uploadKeepsDeclaredCaptureTime() throws Exception {
        Map<String, Object> b = startBody("old.pdf", 100, "INTERNAL");
        b.put("captured_at", "2023-05-01T08:00:00Z");
        JsonNode st = data(post("/uploads"), A_M1, b);
        JsonNode asset = STUB.assets.get(st.path("asset_id").asText()).body();
        assertThat(asset.path("captured_at").asText()).isEqualTo("2023-05-01T08:00:00Z");
        assertThat(asset.path("metadata").has("captured_at_unknown")).isFalse();
        JsonNode plain = data(post("/uploads"), A_M1, startBody("now.pdf", 100, "INTERNAL"));
        assertThat(STUB.assets.get(plain.path("asset_id").asText()).body().path("metadata").path("captured_at_unknown").asBoolean()).isTrue();
        b.put("captured_at", java.time.Instant.now().plusSeconds(86400).toString());
        call(post("/uploads"), A_M1, b, 400);
        b.put("captured_at", "去年");
        call(post("/uploads"), A_M1, b, 400);
    }

    @Test
    void uploadsAreValidatedByRealContent() throws Exception {
        // 发起时的检查
        call(post("/uploads"), A_M1, startBody("tool.exe", 100, "INTERNAL"), 400);
        call(post("/uploads"), A_M1, startBody("big.pdf", 2_000_000, "INTERNAL"), 400);
        call(post("/uploads"), A_M1, startBody("a.mp3", 100, null), 400);
        JsonNode tooHigh = call(post("/uploads"), A_M1, startBody("a.mp3", 100, "SECRET"), 400);
        assertThat(tooHigh.path("message").asText()).contains("INTERNAL");
        call(post("/uploads"), A_ADMIN, startBody("a.mp3", 100, "INTERNAL"), 403);

        // 正常的音频
        JsonNode ok = uploadAndComplete(A_M1, "call.mp3", mp3(90_000, 4096), "INTERNAL");
        JsonNode done = awaitUpload(A_M1, ok.path("upload_id").asText());
        assertThat(done.path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(done.path("detected_type").asText()).isEqualTo("audio/mpeg");
        assertThat(done.path("duration_ms").asLong()).isEqualTo(90_000);
        StubServices.Asset asset = STUB.assets.get(ok.path("asset_id").asText());
        assertThat(asset.orgId()).isEqualTo("ORG-A");
        assertThat(asset.body().path("classification").asText()).isEqualTo("INTERNAL");
        assertThat(asset.body().path("metadata").path("uploader_id").asText()).isEqualTo("A-M1");
        assertThat(STUB.completed.get(ok.path("asset_id").asText()).path("duration_ms").asLong()).isEqualTo(90_000);

        // 伪造扩展名：PDF 改名为 mp3
        JsonNode fake = uploadAndComplete(A_M1, "fake.mp3", "%PDF-1.7 not audio".getBytes(StandardCharsets.US_ASCII), "INTERNAL");
        JsonNode f = awaitUpload(A_M1, fake.path("upload_id").asText());
        assertThat(f.path("status").asText()).isEqualTo("REJECTED");
        assertThat(f.path("reject_reason").asText()).isEqualTo("TYPE_MISMATCH");
        assertThat(STUB.rejected).containsEntry(fake.path("asset_id").asText(), "TYPE_MISMATCH");
        assertThat(events("source.upload.rejected")).anySatisfy(e -> {
            assertThat(e.path("data").path("upload_id").asText()).isEqualTo(fake.path("upload_id").asText());
            assertThat(e.path("data").path("uploader_id").asText()).isEqualTo("A-M1");
            assertThat(e.path("data").path("file_name").asText()).isEqualTo("fake.mp3");
            assertThat(e.path("org_id").asText()).isEqualTo("ORG-A");
        });

        // 超过 6 小时的音频；读不出时长的音频
        assertThat(awaitUpload(A_M1, uploadAndComplete(A_M1, "long.mp3", mp3(7 * 3600_000L, 512), "INTERNAL")
                .path("upload_id").asText()).path("reject_reason").asText()).isEqualTo("TOO_LONG");
        byte[] broken = new byte[512];
        System.arraycopy("ID3".getBytes(StandardCharsets.US_ASCII), 0, broken, 0, 3);
        assertThat(awaitUpload(A_M1, uploadAndComplete(A_M1, "broken.mp3", broken, "INTERNAL")
                .path("upload_id").asText()).path("reject_reason").asText()).isEqualTo("DAMAGED");

        // 病毒样本：拒收并记安全审计
        byte[] eicar = "X5O!P%@AP[4\\PZX54(P^)7CC)7}$EICAR-STANDARD-ANTIVIRUS-TEST-FILE!$H+H*".getBytes(StandardCharsets.US_ASCII);
        JsonNode v = uploadAndComplete(A_M1, "notes.txt", eicar, "UNCLASSIFIED");
        assertThat(awaitUpload(A_M1, v.path("upload_id").asText()).path("reject_reason").asText()).isEqualTo("VIRUS");
        assertThat(admin.queryForList("SELECT payload->>'level' FROM sdk_outbox WHERE topic = 'audit.events' "
                + "AND payload->>'action' = 'source.upload:virus-detected' AND payload->'object'->>'id' = ?",
                String.class, v.path("upload_id").asText())).containsExactly("SECURITY");

        // 内容与已有素材相同：上传照常完成，记下原素材告知上传人（评审 Z04）
        STUB.duplicateOfNext = "AST-ORIGINAL";
        JsonNode dupUp = uploadAndComplete(A_M1, "again.txt", "duplicate body".getBytes(StandardCharsets.UTF_8), "INTERNAL");
        JsonNode dupDone = awaitUpload(A_M1, dupUp.path("upload_id").asText());
        assertThat(dupDone.path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(dupDone.path("duplicate_of").asText()).isEqualTo("AST-ORIGINAL");

        // 实际文件比声明的大
        JsonNode st = data(post("/uploads"), A_M1, startBody("small.txt", 10, "UNCLASSIFIED"));
        STUB.blobs.put(URI.create(st.path("upload_url").asText()).getPath().substring(6), "a much longer text than declared".getBytes());
        data(post("/uploads/" + st.path("upload_id").asText() + "/complete"), A_M1, null);
        assertThat(awaitUpload(A_M1, st.path("upload_id").asText()).path("reject_reason").asText()).isEqualTo("TOO_LARGE");

        // 只有上传人能查看和操作；其他组织看不到
        call(get("/uploads/" + ok.path("upload_id").asText()), A_M2, null, 404);
        call(get("/uploads/" + ok.path("upload_id").asText()), B_M1, null, 404);
        call(post("/uploads/" + ok.path("upload_id").asText() + "/complete"), B_M1, null, 404);
    }

    @Test
    void uploadQuotaExpiryAndScannerOutage() throws Exception {
        // 配额：组织 B 每日 300 万字节（测试默认值）
        data(post("/uploads"), B_M1, startBody("a.pdf", 1_000_000, "INTERNAL"));
        data(post("/uploads"), B_M1, startBody("b.pdf", 1_000_000, "INTERNAL"));
        JsonNode over = call(post("/uploads"), B_M1, startBody("c.pdf", 1_000_001, "INTERNAL"), 429);
        assertThat(over.path("code").asText()).isEqualTo("SRC-LIMIT-0001");
        // 系统管理员调整策略（允许更高密级、更大配额）
        call(put("/admin/upload-quotas"), A_ADMIN, Map.of("org_id", "ORG-B", "daily_bytes", 10_000_000,
                "max_classification", "SECRET"), 403);
        data(put("/admin/upload-quotas"), SYS, Map.of("org_id", "ORG-B", "daily_bytes", 10_000_000, "max_classification", "SECRET"));
        // 管理台的配额页：默认配额 + 已单独设置的组织
        JsonNode quotas = data(get("/admin/upload-quotas"), SYS, null);
        assertThat(quotas.path("default").path("daily_bytes").asLong()).isPositive();
        assertThat(quotas.path("orgs").toString()).contains("ORG-B");
        data(post("/uploads"), B_M1, startBody("c.pdf", 1_000_000, "SECRET"));

        // 上传地址过期：标记 EXPIRED，数据服务删除素材，不计入配额
        JsonNode exp = data(post("/uploads"), B_M1, startBody("late.pdf", 100, "INTERNAL"));
        CLOCK.set(CLOCK.instant().plus(Duration.ofMinutes(20)));
        try {
            // 存根返回的上传地址有效期很长；以本服务记录的有效期为准
            admin.update("UPDATE src_upload SET expires_at = now() - interval '1 minute' WHERE id = ?", exp.path("upload_id").asText());
            uploads.sweep();
        } finally {
            CLOCK.set(null);
        }
        assertThat(data(get("/uploads/" + exp.path("upload_id").asText()), B_M1, null).path("status").asText()).isEqualTo("EXPIRED");
        assertThat(STUB.rejected).containsEntry(exp.path("asset_id").asText(), "EXPIRED");
        call(post("/uploads/" + exp.path("upload_id").asText() + "/complete"), B_M1, null, 409);

        // 病毒扫描不可用：保持“校验中”，不放行；恢复后由后台重新校验
        SCANNER_DOWN.set(true);
        JsonNode pending = uploadAndComplete(B_M1, "doc.pdf", "%PDF-1.4 hello".getBytes(StandardCharsets.US_ASCII), "INTERNAL");
        Thread.sleep(300);
        assertThat(data(get("/uploads/" + pending.path("upload_id").asText()), B_M1, null).path("status").asText())
                .isEqualTo("VALIDATING");
        assertThat(STUB.completed).doesNotContainKey(pending.path("asset_id").asText());
        SCANNER_DOWN.set(false);
        admin.update("UPDATE src_upload SET validating_since = now() - interval '1 hour' WHERE id = ?",
                pending.path("upload_id").asText());
        uploads.sweep();
        assertThat(data(get("/uploads/" + pending.path("upload_id").asText()), B_M1, null).path("status").asText())
                .isEqualTo("ACCEPTED");

        // Word 文档：识别出的类型（71 个字符）能写入记录，校验通过
        JsonNode word = uploadAndComplete(B_M1, "brief.docx",
                "PK\u0003\u0004....[Content_Types].xml....word/document.xml".getBytes(StandardCharsets.ISO_8859_1), "INTERNAL");
        assertThat(awaitUpload(B_M1, word.path("upload_id").asText()).path("status").asText()).isEqualTo("ACCEPTED");
        assertThat(STUB.completed).containsKey(word.path("asset_id").asText());
    }

    // ---------- 数据库 ----------

    @Test
    void applicationAccountIsConfinedByRowLevelSecurity() {
        JdbcTemplate app = new JdbcTemplate(TestPostgres.appDataSource(DB));
        assertThat(app.queryForObject("SELECT count(*) FROM src_upload", Long.class)).isZero();
        assertThat(app.queryForObject("SELECT count(*) FROM src_fingerprint", Long.class)).isZero();
        String part = admin.queryForObject("SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                + "JOIN pg_class p ON p.oid = i.inhparent WHERE p.relname = 'src_fetch_run' LIMIT 1", String.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> app.queryForList("SELECT * FROM " + part))
                .rootCause().hasMessageContaining("permission denied");
        app.execute("SELECT src_maintain(3, 30, 30)");
        // 后台任务只能取到 ID 和组织
        assertThat(app.queryForList("SELECT * FROM src_due_uploads(now())").stream().allMatch(r -> r.size() == 2)).isTrue();
    }

    // ---------- 时钟 ----------

    static final class MutableClock extends Clock {
        private volatile Instant fixed;

        void set(Instant at) {
            fixed = at;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return fixed != null ? fixed : Instant.now();
        }
    }
}
