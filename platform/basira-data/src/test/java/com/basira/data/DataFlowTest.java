package com.basira.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.basira.data.asset.AssetService;
import com.basira.data.event.EventIntake;
import com.basira.data.ontology.OntologyStore;
import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.core.crypto.Digests;
import com.basira.sdk.security.SessionRevocationChecker;
import com.basira.sdk.security.SnapshotPermissionResolver;
import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * 端到端：真实启动服务，数据库以普通账号连接（行级安全生效）；账号权限服务、业务服务（本体）、对象存储由
 * {@link StubServices} 模拟，对象存储校验每个请求的签名。对应《数据知识服务详细设计》第 4 章隔离测试和第 5、6 章的流程。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(DataFlowTest.Beans.class)
class DataFlowTest {

    static final String DB = TestPostgres.createDatabase("data");
    static final RSAKey KEY;
    static final StubServices STUB;
    static final MutableClock CLOCK = new MutableClock();

    static {
        try {
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
            STUB = new StubServices(KEY);
            STUB.ontology = ontology(1);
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
        r.add("data.biz-uri", STUB::uri);
        r.add("data.embedding.model-uri", STUB::uri);
        r.add("data.kb.embed-interval", () -> "3600000");
        r.add("data.blob.endpoint", STUB::uri);
        // 对外地址与内网地址用不同主机名（都指向模拟的对象存储），以区分签发给谁
        r.add("data.blob.public-endpoint", () -> STUB.uri().replace("localhost", "127.0.0.1"));
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AssetService assets;
    @Autowired EventIntake intake;
    @Autowired OntologyStore ontologyStore;
    @Autowired com.basira.data.graph.GraphQuery graphQuery;
    @Autowired SnapshotPermissionResolver permissions;
    @Autowired com.basira.data.graph.AssessmentService assessmentService;
    @Autowired com.basira.data.kb.KnowledgeService knowledge;
    @Autowired com.basira.data.geo.Gazetteer gazetteer;
    @Autowired com.basira.data.geo.GeoAutoFill geoAutoFill;

    final JdbcTemplate admin = new JdbcTemplate(TestPostgres.adminDataSource(DB));
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    void init() throws Exception {
        for (int i = 0; i < 100 && permissions.version() == 0; i++) {
            Thread.sleep(100);
        }
        assertThat(permissions.version()).isEqualTo(1);
    }

    @BeforeEach
    void reset() {
        CLOCK.set(null);
        STUB.bizDown = false;
        STUB.ontology = ontology(1);
    }

    @AfterAll
    void stop() {
        STUB.server.stop(0);
    }

    // ================================================================ 原始层

    @Test
    void presignedUrlsUseInternalEndpointOnlyForServicesThatAskForIt() throws Exception {
        String pub = "http://127.0.0.1:";
        String internal = "http://localhost:";
        // 服务转交给浏览器：缺省是对外地址
        JsonNode forBrowser = data(post("/assets"), SOURCE, "PUBLIC", textAsset("c".repeat(64), "for browser"));
        assertThat(forBrowser.path("upload_url").asText()).startsWith(pub);
        // 服务自己上传：内网地址，并且签名能通过
        JsonNode own = data(post("/assets").param("url_scope", "internal"), SOURCE, "PUBLIC", textAsset("d".repeat(64), "own upload"));
        String put = own.path("upload_url").asText();
        assertThat(put).startsWith(internal);
        assertThat(upload(put, "{\"title\":\"own upload\"}")).isEqualTo(200);
        String id = own.path("id").asText();
        data(post("/assets/" + id + "/complete"), SOURCE, "PUBLIC", Map.of());

        assertThat(data(get("/assets/" + id + "/download-url").param("url_scope", "internal"), SOURCE, "PUBLIC", null)
                .path("url").asText()).startsWith(internal);
        // 用户要内网地址也只给对外地址
        String userUrl = data(get("/assets/" + id + "/download-url").param("url_scope", "internal"), A_MEMBER, null, null)
                .path("url").asText();
        assertThat(userUrl).startsWith(pub);
        assertThat(http.send(HttpRequest.newBuilder(URI.create(userUrl)).GET().build(), HttpResponse.BodyHandlers.ofString()).body())
                .contains("own upload");
        call(get("/assets/" + id + "/download-url").param("url_scope", "lan"), A_MEMBER, null, null, 400);
    }

    @Test
    void newsAssetsAreListedNewestFirstWithSummaries() throws Exception {
        String p1 = newsAsset("PUBLIC", "SRC-NL-BBC", "Port of Aden reopens", "Ships resumed calls at Aden on Monday.", 300);
        String p2 = newsAsset("PUBLIC", "SRC-NL-BBC", "Convoy reaches border", "A convoy reached the border crossing.", 200);
        String p3 = newsAsset("PUBLIC", "SRC-NL-DW", "Talks resume in Geneva", "Delegations met again in Geneva.", 100);
        String a1 = newsAsset("ORG-A", "SRC-NL-BBC", "A internal clipping", "Only organisation A sees this.", 50);
        List<String> ids = List.of("SRC-NL-BBC", "SRC-NL-DW");

        // B 看到 PUBLIC 的新闻，看不到 A 的；按时间倒序
        JsonNode b = data(get("/assets").param("source_type", "news").param("source_id", ids.toArray(String[]::new)), B_MEMBER, null, null);
        assertThat(b.path("items").findValuesAsText("id")).containsExactly(p3, p2, p1);
        JsonNode first = b.path("items").get(0);
        assertThat(first.path("summary").asText()).isEqualTo("Delegations met again in Geneva.");
        assertThat(first.path("url").asText()).startsWith("https://example.org/");
        assertThat(first.path("source_id").asText()).isEqualTo("SRC-NL-DW");
        // A 两者都能看到
        JsonNode a = data(get("/assets").param("source_type", "news").param("source_id", ids.toArray(String[]::new)), A_MEMBER, null, null);
        assertThat(a.path("items").findValuesAsText("id")).containsExactly(a1, p3, p2, p1);
        // 按信源、关键词（标题或摘要，不分大小写）过滤
        JsonNode dw = data(get("/assets").param("source_type", "news").param("source_id", "SRC-NL-DW"), B_MEMBER, null, null);
        assertThat(dw.path("items").findValuesAsText("id")).containsExactly(p3);
        JsonNode kw = data(get("/assets").param("source_type", "news").param("source_id", ids.toArray(String[]::new))
                .param("q", "BORDER crossing"), B_MEMBER, null, null);
        assertThat(kw.path("items").findValuesAsText("id")).containsExactly(p2);
        // 按素材 ID 取（风险队列）：仍受组织可见性限制
        JsonNode byIds = data(get("/assets").param("source_type", "news").param("ids", p1, p3, a1), B_MEMBER, null, null);
        assertThat(byIds.path("items").findValuesAsText("id")).containsExactly(p3, p1);
        // 翻页
        JsonNode page1 = data(get("/assets").param("source_type", "news").param("source_id", ids.toArray(String[]::new))
                .param("limit", "2"), B_MEMBER, null, null);
        assertThat(page1.path("items").findValuesAsText("id")).containsExactly(p3, p2);
        assertThat(page1.path("has_more").asBoolean()).isTrue();
        JsonNode page2 = data(get("/assets").param("source_type", "news").param("source_id", ids.toArray(String[]::new))
                .param("limit", "2").param("before", page1.path("next_before").asText()), B_MEMBER, null, null);
        assertThat(page2.path("items").findValuesAsText("id")).containsExactly(p1);
        assertThat(page2.path("has_more").asBoolean()).isFalse();
        // 文档：按状态、密级、ID 过滤，返回文件信息
        String content = "{\"n\":" + System.nanoTime() + "}";
        Map<String, Object> doc = textAsset(Digests.sha256Hex(content.getBytes(StandardCharsets.UTF_8)), "brief.pdf");
        doc.put("source_type", "document");
        doc.put("mime_type", "application/pdf");
        doc.put("classification", "INTERNAL");
        doc.put("metadata", Map.of("description", "Port survey brief"));
        JsonNode dt = data(post("/assets"), SOURCE, "ORG-A", doc);
        upload(dt.path("upload_url").asText(), content);
        data(post("/assets/" + dt.path("id").asText() + "/complete"), SOURCE, "ORG-A", Map.of());
        String d1 = dt.path("id").asText();
        JsonNode docs = data(get("/assets").param("source_type", "document").param("q", "port survey"), A_MEMBER, null, null);
        assertThat(docs.path("items").findValuesAsText("id")).containsExactly(d1);
        assertThat(docs.path("items").get(0).path("mime_type").asText()).isEqualTo("application/pdf");
        assertThat(docs.path("items").get(0).path("classification").asText()).isEqualTo("INTERNAL");
        assertThat(docs.path("items").get(0).path("status").asText()).isEqualTo("STORED");
        assertThat(data(get("/assets").param("source_type", "document").param("q", d1), A_MEMBER, null, null)
                .path("items").findValuesAsText("id")).containsExactly(d1);
        assertThat(data(get("/assets").param("source_type", "document").param("q", "port survey").param("status", "PROCESSED"),
                A_MEMBER, null, null).path("items")).isEmpty();
        assertThat(data(get("/assets").param("source_type", "document").param("q", "port survey").param("classification", "SECRET"),
                A_MEMBER, null, null).path("items")).isEmpty();
        assertThat(data(get("/assets").param("source_type", "document").param("q", "port survey"), B_MEMBER, null, null)
                .path("items")).isEmpty();
        call(get("/assets").param("source_type", "document").param("status", "UPLOADING"), A_MEMBER, null, null, 400);
        // 只允许文本、文档、音频类来源
        call(get("/assets").param("source_type", "image"), B_MEMBER, null, null, 400);
        call(get("/assets").param("source_type", "news").param("before", "yesterday"), B_MEMBER, null, null, 400);
    }

    String newsAsset(String org, String sourceId, String title, String summary, int agoSeconds) throws Exception {
        String content = "{\"title\":\"" + title + "\",\"n\":" + System.nanoTime() + "}";
        Map<String, Object> m = textAsset(Digests.sha256Hex(content.getBytes(StandardCharsets.UTF_8)), title);
        m.put("source_id", sourceId);
        m.put("captured_at", Instant.now().minusSeconds(agoSeconds).toString());
        m.put("metadata", Map.of("url", "https://example.org", "summary", summary));
        JsonNode t = data(post("/assets"), SOURCE, org, m);
        upload(t.path("upload_url").asText(), content);
        data(post("/assets/" + t.path("id").asText() + "/complete"), SOURCE, org, Map.of());
        return t.path("id").asText();
    }

    @Test
    void assessmentStructuredFieldsAreValidatedFilteredAndFrozenWhenVerified() throws Exception {
        String n = String.valueOf(System.nanoTime());
        String ent = "ENT-SF" + n;
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now());
        admin.update("""
                INSERT INTO gr_entity (id, org_id, type, ontology_version, label, origin, tier, state, version, created_at, updated_at)
                VALUES (?, 'ORG-A', 'organization', 1, 'Structured Co', 'EXTRACTED', 'CANDIDATE', 'active', 1, ?, ?)""", ent, now, now);
        Map<String, Object> base = new java.util.HashMap<>(Map.of("title", "结构化 " + n, "statement", "...", "reason", "create",
                "author_id", "A-M1", "basis", List.of(Map.of("type", "entity", "id", ent))));
        // 填了置信度就要写理由；取值必须在词表内；备选假设、缺口有格式要求
        Map<String, Object> noReason = new java.util.HashMap<>(base);
        noReason.put("confidence", "high");
        call(post("/assessments"), BIZ, "ORG-A", noReason, 400);
        Map<String, Object> badTerm = new java.util.HashMap<>(base);
        badTerm.put("likelihood", "probably");
        call(post("/assessments"), BIZ, "ORG-A", badTerm, 400);
        Map<String, Object> badGap = new java.util.HashMap<>(base);
        badGap.put("gaps", List.of("only text"));
        call(post("/assessments"), BIZ, "ORG-A", badGap, 400);

        Map<String, Object> ok = new java.util.HashMap<>(base);
        ok.putAll(Map.of("likelihood", "very_likely", "confidence", "medium", "confidence_rationale", "两个独立信源",
                "alternatives", List.of("例行补给", " "), "gaps", List.of(Map.of("gap", "确切位置", "suggestion", "调取 AIS"))));
        String id = data(post("/assessments"), BIZ, "ORG-A", ok).path("id").asText();
        JsonNode a = data(get("/assessments/" + id), A_MEMBER, null, null);
        assertThat(a.path("likelihood").asText()).isEqualTo("very_likely");
        assertThat(a.path("confidence_rationale").asText()).isEqualTo("两个独立信源");
        assertThat(a.path("alternatives")).hasSize(1);
        assertThat(a.path("gaps").get(0).path("suggestion").asText()).isEqualTo("调取 AIS");
        String plain = data(post("/assessments"), BIZ, "ORG-A", base).path("id").asText();
        assertThat(data(get("/assessments/" + plain), A_MEMBER, null, null).path("confidence").isNull()).isTrue();

        // 过滤：可能性、置信度；unknown 表示未填
        assertThat(data(get("/assessments").param("q", n).param("likelihood", "very_likely"), A_MEMBER, null, null)
                .findValuesAsText("id")).containsExactly(id);
        assertThat(data(get("/assessments").param("q", n).param("confidence", "unknown"), A_MEMBER, null, null)
                .findValuesAsText("id")).containsExactly(plain);
        assertThat(data(get("/assessments").param("q", n).param("confidence", "medium"), A_MEMBER, null, null)
                .get(0).path("confidence").asText()).isEqualTo("medium");
        call(get("/assessments").param("confidence", "certain"), A_MEMBER, null, null, 400);

        // 修改：只改可能性时其他字段沿用；清空置信度时理由一并清空
        Map<String, Object> upd = new java.util.HashMap<>(Map.of("expected_version", 1, "reason", "edit", "likelihood", "likely"));
        data(put("/assessments/" + id), BIZ, "ORG-A", upd);
        a = data(get("/assessments/" + id), A_MEMBER, null, null);
        assertThat(a.path("likelihood").asText()).isEqualTo("likely");
        assertThat(a.path("confidence").asText()).isEqualTo("medium");
        java.util.HashMap<String, Object> clear = new java.util.HashMap<>(Map.of("expected_version", 2, "reason", "edit"));
        clear.put("confidence", null);
        data(put("/assessments/" + id), BIZ, "ORG-A", clear);
        a = data(get("/assessments/" + id), A_MEMBER, null, null);
        assertThat(a.path("confidence").isNull()).isTrue();
        assertThat(a.path("confidence_rationale").isNull()).isTrue();

        // 已核实的结论不能改结构化字段
        admin.update("UPDATE gr_assessment SET state = 'verified', approval_id = 'APR-SF' WHERE id = ?", id);
        call(put("/assessments/" + id), BIZ, "ORG-A", Map.of("expected_version", 3, "reason", "edit", "gaps", List.of()), 409);
    }

    @Test
    void fusionQueriesPickEvidenceByFamilyFindAssessmentsByBasisAndAssetObjects() throws Exception {
        String a1 = newsAsset("ORG-A", "SRC-FQ", "Sea Lion at Aden", "x", 3000);
        String a2 = newsAsset("ORG-A", "SRC-FQ", "Sea Lion again", "x", 2000);
        String a3 = newsAsset("ORG-A", "SRC-FQ", "Sea Lion third", "x", 1000);
        String n = String.valueOf(System.nanoTime());
        String ship = "ENT-FS" + n, port = "ENT-FP" + n, rel = "REL-F" + n;
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now());
        for (String[] e : List.of(new String[] {ship, "Sea Lion"}, new String[] {port, "Aden"})) {
            admin.update("""
                    INSERT INTO gr_entity (id, org_id, type, ontology_version, label, origin, tier, state, version, created_at, updated_at)
                    VALUES (?, 'ORG-A', 'organization', 1, ?, 'EXTRACTED', 'CANDIDATE', 'active', 1, ?, ?)""", e[0], e[1], now, now);
        }
        admin.update("""
                INSERT INTO gr_relation (id, org_id, source_entity_id, target_entity_id, type, ontology_version, tier, state, version,
                  created_at, updated_at) VALUES (?, 'ORG-A', ?, ?, 'located_at', 1, 'CANDIDATE', 'system_discovered', 1, ?, ?)""",
                rel, ship, port, now, now);
        // 三条关系证据：两条 osint（较新的一条在 a3）、一条 sigint（最旧）
        String[][] evs = {{a1, "sigint", "300"}, {a2, "osint", "200"}, {a3, "osint", "100"}};
        for (int i = 0; i < evs.length; i++) {
            admin.update("""
                    INSERT INTO gr_evidence (id, org_id, relation_id, asset_id, asset_org_id, source_family, captured_at, snippet, created_at)
                    VALUES (?, 'ORG-A', ?, ?, 'ORG-A', ?, ?, ?, ?)""", "EVD-F" + n + "-" + i, rel, evs[i][0], evs[i][1],
                    java.sql.Timestamp.from(Instant.now().minusSeconds(Long.parseLong(evs[i][2]))), "snippet " + i, now);
        }
        admin.update("""
                INSERT INTO gr_evidence (id, org_id, entity_id, asset_id, asset_org_id, source_family, captured_at, created_at)
                VALUES (?, 'ORG-A', ?, ?, 'ORG-A', 'osint', ?, ?)""", "EVD-F" + n + "-e", ship, a1, now, now);
        // 每个对象 2 条：各信源族最新的一条（osint 取 a3、sigint 取 a1），按时间倒序
        JsonNode ev = data(post("/graph/evidence:query"), A_MEMBER, null,
                Map.of("relation_ids", List.of(rel), "entity_ids", List.of(ship), "per_object", 2));
        JsonNode r = ev.path("relations").path(rel);
        assertThat(r.path("total").asInt()).isEqualTo(3);
        assertThat(r.path("items").findValuesAsText("asset_id")).containsExactly(a3, a1);
        assertThat(r.path("items").get(0).path("asset_title").asText()).isEqualTo("Sea Lion third");
        assertThat(r.path("items").get(1).path("source_family").asText()).isEqualTo("sigint");
        assertThat(ev.path("entities").path(ship).path("items")).hasSize(1);
        call(post("/graph/evidence:query"), A_MEMBER, null, Map.of("relation_ids", List.of(rel), "per_object", 9), 400);
        // 其他组织看不到
        assertThat(data(post("/graph/evidence:query"), B_MEMBER, null, Map.of("relation_ids", List.of(rel))).path("relations")).isEmpty();

        // 按依据查结论
        String asm = "ASM-F" + n;
        admin.update("""
                INSERT INTO gr_assessment (id, org_id, title, statement, state, basis, version, created_by, created_at, updated_at)
                VALUES (?, 'ORG-A', 'Sea Lion at Aden', 'x', 'pending_confirmation', ?::jsonb, 1, 'A-MEM', ?, ?)""",
                asm, "[{\"type\":\"relation\",\"id\":\"" + rel + "\",\"version\":1}]", now, now);
        JsonNode by = data(get("/assessments").param("basis_any", "relation:" + rel, "entity:" + port), A_MEMBER, null, null);
        assertThat(by).hasSize(1);
        assertThat(by.get(0).path("id").asText()).isEqualTo(asm);
        assertThat(by.get(0).path("basis").get(0).path("id").asText()).isEqualTo(rel);
        assertThat(data(get("/assessments").param("basis_any", "relation:" + rel).param("states", "verified"), A_MEMBER, null, null)).isEmpty();
        assertThat(data(get("/assessments").param("basis_any", "entity:" + port), A_MEMBER, null, null)).isEmpty();
        call(get("/assessments").param("basis_any", "asset:x"), A_MEMBER, null, null, 400);
        assertThat(data(get("/assessments").param("basis_any", "relation:" + rel), B_MEMBER, null, null)).isEmpty();

        // 素材关联的图谱对象；没有 Idempotency-Key 也可以调用（只读）
        JsonNode go = data(post("/assets/graph-objects"), A_MEMBER, null, Map.of("asset_ids", List.of(a1, "AST-NONE")));
        assertThat(go.path("asset_ids").toString()).contains(a1).doesNotContain("AST-NONE");
        assertThat(go.path("relation_ids").toString()).contains(rel);
        assertThat(go.path("entity_ids").toString()).contains(ship, port);
        assertThat(data(post("/assets/graph-objects"), B_MEMBER, null, Map.of("asset_ids", List.of(a1))).path("asset_ids")).isEmpty();
    }

    @Test
    void correlationsGroupAssetsSharingRareEntitiesAndRelations() throws Exception {
        String a1 = newsAsset("ORG-A", "SRC-COR", "Tanker Sea Wolf docks at Bandar Abbas", "x", 3600);
        String a2 = newsAsset("ORG-A", "SRC-COR2", "Sea Wolf seen loading at Bandar Abbas", "x", 1800);
        String a3 = newsAsset("ORG-A", "SRC-COR", "Intercept mentions Night Heron", "x", 600);
        String p1 = newsAsset("PUBLIC", "SRC-COR", "Night Heron spotted", "x", 300);
        String a4 = newsAsset("ORG-A", "SRC-COR", "Iran statement", "x", 200);
        String a5 = newsAsset("ORG-A", "SRC-COR", "Iran exercise", "x", 100);
        String n = String.valueOf(System.nanoTime());
        String ship = "ENT-CS" + n, port = "ENT-CP" + n, iran = "ENT-CI" + n, heronA = "ENT-CHA" + n, heronP = "ENT-CHP" + n;
        String rel = "REL-C" + n;
        java.sql.Timestamp now = java.sql.Timestamp.from(Instant.now());
        for (String[] e : List.of(new String[] {ship, "ORG-A", "Sea Wolf", null}, new String[] {port, "ORG-A", "Bandar Abbas", null},
                new String[] {iran, "ORG-A", "Iran", null}, new String[] {heronP, "PUBLIC", "Night Heron", null},
                new String[] {heronA, "ORG-A", "Night Heron", heronP})) {
            admin.update("""
                    INSERT INTO gr_entity (id, org_id, type, ontology_version, label, origin, tier, state, version, created_at, updated_at,
                      public_entity_id) VALUES (?, ?, 'organization', 1, ?, 'EXTRACTED', 'CANDIDATE', 'active', 1, ?, ?, ?)""",
                    e[0], e[1], e[2], now, now, e[3]);
        }
        admin.update("""
                INSERT INTO gr_relation (id, org_id, source_entity_id, target_entity_id, type, ontology_version, tier, state, version,
                  created_at, updated_at) VALUES (?, 'ORG-A', ?, ?, 'located_at', 1, 'CANDIDATE', 'system_discovered', 1, ?, ?)""",
                rel, ship, port, now, now);
        int[] seq = {0};
        java.util.function.BiConsumer<String, String[]> ev = (asset, x) -> admin.update("""
                INSERT INTO gr_evidence (id, org_id, entity_id, relation_id, asset_id, asset_org_id, source_family, captured_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, 'osint', ?, ?)""", "EVD-C" + n + "-" + (seq[0]++), x[0], x[1], x[2], asset, x[3], now, now);
        // a1、a2：同一条关系（Sea Wolf 位于 Bandar Abbas）；四条组织素材都提到常见实体 Iran
        for (String a : List.of(a1, a2)) {
            ev.accept(a, new String[] {"ORG-A", null, rel, "ORG-A"});
        }
        for (String a : List.of(a1, a2, a4, a5)) {
            ev.accept(a, new String[] {"ORG-A", iran, null, "ORG-A"});
        }
        // a3（组织实体关联了公共实体）与公共新闻 p1（公共实体）：只有一个共同实体，但它少见
        ev.accept(a3, new String[] {"ORG-A", heronA, null, "ORG-A"});
        ev.accept(p1, new String[] {"PUBLIC", heronP, null, "PUBLIC"});

        List<String> all = List.of(a1, a2, a3, p1, a4, a5);
        JsonNode r = data(post("/assets/correlations"), A_MEMBER, null, Map.of("asset_ids", all));
        assertThat(r.path("analyzed").asInt()).isEqualTo(6);
        JsonNode groups = r.path("groups");
        assertThat(groups).hasSize(2);
        JsonNode g1 = groups.get(0);
        assertThat(g1.path("assets").findValuesAsText("id")).containsExactly(a1, a2);
        assertThat(g1.path("dimensions").toString()).contains("entity", "relation", "time");
        assertThat(g1.path("shared_relations").get(0).path("source_label").asText()).isEqualTo("Sea Wolf");
        assertThat(g1.path("shared_entities").findValuesAsText("label")).contains("Sea Wolf", "Bandar Abbas");
        assertThat(g1.path("confidence").asInt()).isBetween(50, 100);
        // 跨平台同发现：两个信源，按首次报道时间排序
        assertThat(g1.path("platform_count").asInt()).isEqualTo(2);
        assertThat(g1.path("platforms").findValuesAsText("key")).containsExactly("SRC-COR", "SRC-COR2");
        assertThat(g1.path("platforms").get(0).path("first_asset_id").asText()).isEqualTo(a1);
        assertThat(g1.path("assets").get(1).path("source_id").asText()).isEqualTo("SRC-COR2");
        JsonNode g2 = groups.get(1);
        assertThat(g2.path("assets").findValuesAsText("id")).containsExactly(a3, p1);
        assertThat(g2.path("shared_entities").get(0).path("id").asText()).isEqualTo(heronP);
        // 只靠常见实体 Iran 的 a4、a5 不成组
        assertThat(groups.toString()).doesNotContain(a4).doesNotContain(a5);
        // 组标识稳定（与素材顺序无关）
        JsonNode again = data(post("/assets/correlations"), A_MEMBER, null, Map.of("asset_ids", List.of(a5, a4, p1, a3, a2, a1)));
        assertThat(again.path("groups").get(0).path("id").asText()).isEqualTo(g1.path("id").asText());
        // 单条素材的同事件报道
        JsonNode se = data(get("/assets/" + a1 + "/same-event"), A_MEMBER, null, null);
        assertThat(se.path("platform_count").asInt()).isEqualTo(2);
        assertThat(se.path("reports").findValuesAsText("id")).containsExactly(a2);
        assertThat(se.path("reports").get(0).path("shared_entities").toString()).contains("Sea Wolf");
        JsonNode lone = data(get("/assets/" + a4 + "/same-event"), A_MEMBER, null, null);
        assertThat(lone.path("platform_count").asInt()).isEqualTo(1);
        assertThat(lone.path("reports")).isEmpty();
        assertThat(data(get("/assets/" + p1 + "/same-event"), A_MEMBER, null, null).path("reports").findValuesAsText("id")).containsExactly(a3);
        call(get("/assets/" + a1 + "/same-event"), B_MEMBER, null, null, 404);
        call(get("/assets/" + a1 + "/same-event").param("hours", "500"), A_MEMBER, null, null, 400);
        // 最近的素材按来源类型过滤
        JsonNode news = data(post("/assets/correlations"), A_MEMBER, null, Map.of("hours", 2, "source_types", List.of("news")));
        assertThat(news.path("groups").toString()).contains(a1);
        JsonNode docs = data(post("/assets/correlations"), A_MEMBER, null, Map.of("hours", 2, "source_types", List.of("document")));
        assertThat(docs.path("groups").toString()).doesNotContain(a1);
        // 组织 B 看不到 A 的素材和图谱：只剩公共新闻
        JsonNode b = data(post("/assets/correlations"), B_MEMBER, null, Map.of("asset_ids", all));
        assertThat(b.path("analyzed").asInt()).isEqualTo(1);
        assertThat(b.path("groups")).isEmpty();
        // 只读：不要求 Idempotency-Key（业务服务转发时带着用户请求的键，不能被当作“同一请求正在处理”）
        MvcResult noKey = mvc.perform(post("/assets/correlations").header("Authorization", "Bearer " + A_MEMBER)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("asset_ids", all)))).andReturn();
        assertThat(noKey.getResponse().getStatus()).as(noKey.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        // 参数校验
        call(post("/assets/correlations"), A_MEMBER, null, Map.of("hours", 500), 400);
        call(post("/assets/correlations"), A_MEMBER, null, Map.of("asset_ids", "x"), 400);
    }

    @Test
    void textAssetIsRegisteredUploadedAndDeduplicated() throws Exception {
        String hash = "a".repeat(64);
        JsonNode t = data(post("/assets"), SOURCE, "PUBLIC", textAsset(hash, "Ship seen near port"));
        assertThat(t.path("existing").asBoolean()).isFalse();
        String id = t.path("id").asText();
        assertThat(upload(t.path("upload_url").asText(), "{\"title\":\"Ship seen near port\"}")).isEqualTo(200);

        JsonNode done = data(post("/assets/" + id + "/complete"), SOURCE, "PUBLIC", Map.of("size_bytes", 31, "mime_type", "application/json"));
        assertThat(done.path("status").asText()).isEqualTo("STORED");
        // 重复完成：返回当前状态，不重复发事件
        data(post("/assets/" + id + "/complete"), SOURCE, "PUBLIC", Map.of());
        assertThat(events("data.asset.stored").stream().filter(e -> e.path("data").path("asset_id").asText().equals(id))).hasSize(1);
        JsonNode stored = events("data.asset.stored").stream().filter(e -> e.path("data").path("asset_id").asText().equals(id)).findFirst().orElseThrow();
        assertThat(stored.path("data").path("classification").asText()).isEqualTo("UNCLASSIFIED");
        assertThat(stored.path("org_id").asText()).isEqualTo("PUBLIC");

        // 同指纹再次登记：返回已有素材，不给上传地址
        JsonNode again = data(post("/assets"), SOURCE, "PUBLIC", textAsset(hash, "Ship seen near port"));
        assertThat(again.path("existing").asBoolean()).isTrue();
        assertThat(again.path("id").asText()).isEqualTo(id);
        assertThat(again.has("upload_url")).isFalse();

        // 业务组织的用户能读公共素材，并通过 5 分钟有效的地址下载
        JsonNode meta = data(get("/assets/" + id), A_MEMBER, null, null);
        assertThat(meta.path("org_id").asText()).isEqualTo("PUBLIC");
        String url = data(get("/assets/" + id + "/download-url"), A_MEMBER, null, null).path("url").asText();
        assertThat(url).contains("X-Amz-Expires=300");
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("Ship seen near port");
        // 篡改地址（换成别的对象）签名不再有效
        HttpResponse<String> forged = http.send(HttpRequest.newBuilder(URI.create(url.replace(id, id + "X"))).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(forged.statusCode()).isEqualTo(403);
    }

    @Test
    void userUploadIsHashedOnCompleteAndDuplicatesAreDetected() throws Exception {
        JsonNode t1 = data(post("/assets"), SOURCE, "ORG-A", uploadAsset("报告 1.pdf"));
        String id1 = t1.path("id").asText();
        String key1 = admin.queryForObject("SELECT blob_key FROM da_asset WHERE id = ?", String.class, id1);
        assertThat(key1).startsWith("ORG-A/").endsWith("/" + id1 + "/1.pdf");
        upload(t1.path("upload_url").asText(), "%PDF-1.4 same content");

        // 上传中：信源服务可以取下载地址做校验，用户不行
        data(get("/assets/" + id1 + "/download-url"), SOURCE, "ORG-A", null);
        call(get("/assets/" + id1 + "/download-url"), A_MEMBER, null, null, 409);
        // 声明大小与实际不符
        call(post("/assets/" + id1 + "/complete"), SOURCE, "ORG-A", Map.of("size_bytes", 5), 400);

        JsonNode d1 = data(post("/assets/" + id1 + "/complete"), SOURCE, "ORG-A", Map.of("duration_ms", 1234));
        assertThat(d1.path("status").asText()).isEqualTo("STORED");
        String expected = Digests.sha256Hex("%PDF-1.4 same content".getBytes(StandardCharsets.UTF_8));
        assertThat(admin.queryForObject("SELECT content_hash FROM da_asset WHERE id = ?", String.class, id1)).isEqualTo(expected);

        // 同一内容以更高密级再次上传：判为重复，原素材取较高的密级（评审 Z04）
        Map<String, Object> higher = uploadAsset("copy.pdf");
        higher.put("classification", "CONFIDENTIAL");
        JsonNode t2 = data(post("/assets"), SOURCE, "ORG-A", higher);
        upload(t2.path("upload_url").asText(), "%PDF-1.4 same content");
        JsonNode d2 = data(post("/assets/" + t2.path("id").asText() + "/complete"), SOURCE, "ORG-A", Map.of());
        assertThat(d2.path("status").asText()).isEqualTo("DUPLICATE");
        assertThat(d2.path("duplicate_of").asText()).isEqualTo(id1);
        assertThat(admin.queryForObject("SELECT classification FROM da_asset WHERE id = ?", String.class, id1))
                .isEqualTo("CONFIDENTIAL");
        String key2 = admin.queryForObject("SELECT blob_key FROM da_asset WHERE id = ?", String.class, t2.path("id").asText());
        assertThat(STUB.objects).doesNotContainKey(key2);

        // 获取记录（评审 Z04）：一份内容两次获取，两次的密级、文件名都保留
        JsonNode prov = data(get("/assets/" + id1 + "/acquisitions"), A_MEMBER, null, null);
        assertThat(prov.path("acquisitions")).hasSize(2);
        assertThat(prov.path("acquisitions").get(1).path("kind").asText()).isEqualTo("DUPLICATE");
        assertThat(prov.path("acquisitions").get(1).path("classification").asText()).isEqualTo("CONFIDENTIAL");
        assertThat(prov.path("acquisitions").get(1).path("upload_asset_id").asText()).isEqualTo(t2.path("id").asText());
        call(get("/assets/" + id1 + "/acquisitions"), B_MEMBER, null, null, 404);

        // 纠正密级、语种（评审 Z04、Z17）：升密立即生效；降密必须带审批单号；都记纠正记录并发事件
        Map<String, Object> up = Map.of("classification", "SECRET", "reason", "来源敏感", "actor_id", "A-M1");
        call(post("/assets/" + id1 + "/correct"), SOURCE, "ORG-A", up, 403); // 只有业务服务代为写入
        call(post("/assets/" + id1 + "/correct"), BIZ, "ORG-A", Map.of("classification", "SECRET", "actor_id", "A-M1"), 400);
        call(post("/assets/" + id1 + "/correct"), BIZ, "ORG-A", Map.of("classification", "绝密", "reason", "x", "actor_id", "A-M1"), 400);
        JsonNode c1 = data(post("/assets/" + id1 + "/correct"), BIZ, "ORG-A", up);
        assertThat(c1.path("classification").asText()).isEqualTo("SECRET");
        assertThat(events("data.asset.reclassified").toString()).contains("\"to\":\"SECRET\"").contains("correction");
        call(post("/assets/" + id1 + "/correct"), BIZ, "ORG-A", Map.of("classification", "INTERNAL", "reason", "误定", "actor_id", "A-M1"), 409);
        JsonNode c2 = data(post("/assets/" + id1 + "/correct"), BIZ, "ORG-A", Map.of("classification", "INTERNAL", "language", "ar",
                "reason", "复核后降密", "actor_id", "A-R1", "approval_id", "APR-1"));
        assertThat(c2.path("classification").asText()).isEqualTo("INTERNAL");
        assertThat(c2.path("language").asText()).isEqualTo("ar");
        call(post("/assets/" + id1 + "/correct"), BIZ, "ORG-A", Map.of("language", "Arabic", "reason", "x", "actor_id", "A-M1"), 400);
        call(post("/assets/" + id1 + "/correct"), BIZ, "ORG-B", up, 404);
        JsonNode cors = data(get("/assets/" + id1 + "/acquisitions"), A_MEMBER, null, null).path("corrections");
        assertThat(cors).hasSize(3);
        assertThat(cors.toString()).contains("APR-1").contains("复核后降密").contains("\"field\":\"language\"");
        assertThat(events("data.asset.corrected")).isNotEmpty();

        // 同样的内容在另一个组织不算重复
        JsonNode t3 = data(post("/assets"), SOURCE, "ORG-B", uploadAsset("b.pdf"));
        upload(t3.path("upload_url").asText(), "%PDF-1.4 same content");
        assertThat(data(post("/assets/" + t3.path("id").asText() + "/complete"), SOURCE, "ORG-B", Map.of())
                .path("status").asText()).isEqualTo("STORED");

        // 拒收：删除文件，重复拒收无副作用，已拒收的不能再完成
        JsonNode t4 = data(post("/assets"), SOURCE, "ORG-A", uploadAsset("virus.pdf"));
        String id4 = t4.path("id").asText();
        upload(t4.path("upload_url").asText(), "%PDF EICAR");
        assertThat(data(post("/assets/" + id4 + "/reject"), SOURCE, "ORG-A", Map.of("reason", "virus")).path("status").asText())
                .isEqualTo("REJECTED");
        data(post("/assets/" + id4 + "/reject"), SOURCE, "ORG-A", Map.of("reason", "virus"));
        assertThat(STUB.objects.keySet()).noneMatch(k -> k.contains(id4));
        call(post("/assets/" + id4 + "/complete"), SOURCE, "ORG-A", Map.of(), 409);
        assertThat(STUB.badSignatures.get()).isZero();
    }

    @Test
    void unfinishedRegistrationsExpire() throws Exception {
        JsonNode t = data(post("/assets"), SOURCE, "ORG-B", uploadAsset("late.pdf"));
        String id = t.path("id").asText();
        upload(t.path("upload_url").asText(), "%PDF partial");
        CLOCK.set(Instant.now().plus(Duration.ofMinutes(30)));
        assertThat(assets.sweepExpired()).isGreaterThanOrEqualTo(1);
        assertThat(admin.queryForObject("SELECT status FROM da_asset WHERE id = ?", String.class, id)).isEqualTo("EXPIRED");
        assertThat(STUB.objects.keySet()).noneMatch(k -> k.contains(id));
        CLOCK.set(null);
        call(post("/assets/" + id + "/complete"), SOURCE, "ORG-B", Map.of(), 409);
    }

    @Test
    void organizationsAreIsolated() throws Exception {
        String a = storedAsset("ORG-A", "A secret memo", "secret body");
        call(get("/assets/" + a), B_MEMBER, null, null, 404);
        call(get("/assets/" + a + "/download-url"), B_MEMBER, null, null, 404);
        data(get("/assets/" + a), A_MEMBER, null, null);
        // 服务以 B 的身份也看不到 A 的素材，不能完成或拒收
        call(post("/assets/" + a + "/reject"), SOURCE, "ORG-B", Map.of("reason", "x"), 404);
        // 没有 data.public:write 的服务不能写 PUBLIC；平台组织没有业务数据
        call(post("/assets"), SOURCE_NO_PUBLIC, "PUBLIC", textAsset("b".repeat(64), "x"), 403);
        call(post("/assets"), SOURCE, "PLATFORM", textAsset("c".repeat(64), "x"), 403);
        // 用户不能调用写接口
        call(post("/assets"), A_MEMBER, null, textAsset("d".repeat(64), "x"), 403);
        // 数据库层面：应用账号即使绕过服务代码，也只能看到本组织和 PUBLIC
        JdbcTemplate app = new JdbcTemplate(TestPostgres.appDataSource(DB));
        Integer seen = app.execute((java.sql.Connection c) -> {
            try (var st = c.createStatement()) {
                st.execute("SELECT set_config('app.org_id', 'ORG-B', false)");
                try (var rs = st.executeQuery("SELECT count(*) FROM da_asset WHERE org_id = 'ORG-A'")) {
                    rs.next();
                    return rs.getInt(1);
                }
            }
        });
        assertThat(seen).isZero();
    }

    // ================================================================ 航迹

    @Test
    void trackBatchesAreStoredOnceAndQueryable() throws Exception {
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        List<Map<String, Object>> pts = List.of(
                point(now.minusSeconds(20), 33.0, 44.0),
                point(now.minusSeconds(10), 33.1, 44.1),
                Map.of("ts", now.toString(), "lat", 99.0, "lng", 44.0, "source", "adsb.lol")); // 坏点忽略
        Map<String, String> headers = Map.of("event_id", "EVT-T1", "org_id", "PUBLIC");
        assertThat(intake.handle(headers, trackEvent("EVT-T1", "basira-source", pts))).isTrue();
        assertThat(intake.handle(headers, trackEvent("EVT-T1", "basira-source", pts))).isFalse(); // 重复投递
        intake.handle(Map.of("event_id", "EVT-T2", "org_id", "PUBLIC"), trackEvent("EVT-T2", "basira-source", pts)); // 同样的点再发一次
        assertThatThrownBy(() -> intake.handle(Map.of("event_id", "EVT-T3", "org_id", "PUBLIC"),
                trackEvent("EVT-T3", "basira-biz", pts))).isInstanceOf(IllegalArgumentException.class);
        // 只交给规则判断的点（态势全球航迹，archive=false）不保存；整批都是时不记消费记录
        Map<String, Object> ruleOnly = new java.util.LinkedHashMap<>(point(now.minusSeconds(5), 33.2, 44.2));
        ruleOnly.put("archive", false);
        assertThat(intake.handle(Map.of("event_id", "EVT-T4", "org_id", "PUBLIC"), trackEvent("EVT-T4", "basira-source", List.of(ruleOnly))))
                .isFalse();
        assertThat(admin.queryForObject("SELECT count(*) FROM sdk_consumed_event WHERE event_id = 'EVT-T4'", Integer.class)).isZero();

        JsonNode track = data(get("/tracks/ABC123/points").param("from", now.minusSeconds(60).toString())
                .param("to", now.plusSeconds(60).toString()), A_MEMBER, null, null);
        assertThat(track.path("points")).hasSize(2);
        assertThat(track.path("points").get(1).path("lat").asDouble()).isEqualTo(33.1);
        JsonNode area = data(get("/tracks").param("bbox", "43,32,45,34").param("from", now.minusSeconds(60).toString())
                .param("to", now.plusSeconds(60).toString()), A_MEMBER, null, null);
        assertThat(area.path("tracks")).hasSize(1);
        assertThat(area.path("tracks").get(0).path("lat").asDouble()).isEqualTo(33.1);
        // 查询时间段过长
        call(get("/tracks/ABC123/points").param("from", now.minus(Duration.ofDays(3)).toString()).param("to", now.toString()),
                A_MEMBER, null, null, 400);

        // 保留航迹段：复制当时的点，归登记的组织；同一引用重复登记返回已有的段
        Map<String, Object> seg = Map.of("from", now.minusSeconds(60).toString(), "to", now.plusSeconds(60).toString(),
                "ref_type", "alert", "ref_id", "ALT-T1", "reason", "track anomaly");
        JsonNode kept = data(post("/tracks/ABC123/segments"), BIZ, "ORG-A", seg);
        assertThat(kept.path("point_count").asInt()).isEqualTo(2);
        assertThat(kept.path("created").asBoolean()).isTrue();
        assertThat(data(post("/tracks/ABC123/segments"), BIZ, "ORG-A", seg).path("created").asBoolean()).isFalse();
        // 交叉印证引用的航迹段（设计 4.4）
        assertThat(data(post("/tracks/ABC123/segments"), BIZ, "ORG-A", Map.of("from", now.minusSeconds(60).toString(),
                "to", now.plusSeconds(60).toString(), "ref_type", "corroboration", "ref_id", "COR-T1")).path("created").asBoolean()).isTrue();
        call(post("/tracks/ABC123/segments"), BIZ, "ORG-A", Map.of("from", now.minusSeconds(60).toString(),
                "to", now.plusSeconds(60).toString(), "ref_type", "bogus", "ref_id", "X"), 400);
        call(post("/tracks/NOSUCH/segments"), BIZ, "ORG-A", Map.of("from", now.minusSeconds(60).toString(),
                "to", now.plusSeconds(60).toString(), "ref_type", "alert", "ref_id", "ALT-T2"), 400);
        // 航迹点删除（分区到期）后，A 仍能看到保留的点，B 看不到
        admin.update("DELETE FROM da_track_point WHERE track_key = 'ABC123'");
        JsonNode retained = data(get("/tracks/ABC123/points").param("from", now.minusSeconds(60).toString())
                .param("to", now.plusSeconds(60).toString()), A_MEMBER, null, null);
        assertThat(retained.path("points")).hasSize(2);
        assertThat(retained.path("points").get(0).path("retained").asBoolean()).isTrue();
        assertThat(retained.path("points").get(1).path("lat").asDouble()).isEqualTo(33.1);
        assertThat(data(get("/tracks/ABC123/points").param("from", now.minusSeconds(60).toString())
                .param("to", now.plusSeconds(60).toString()), B_MEMBER, null, null).path("points")).isEmpty();
    }

    // ================================================================ 机器层

    @Test
    void machineResultsAreVersionedByTask() throws Exception {
        String asset = storedAsset("PUBLIC", "Radio intercept", "body");
        data(put("/assets/" + asset + "/machine-results/T1"), MODEL, "PUBLIC", machineResult("whisper-v1", "Zhang San"));
        JsonNode segs = data(get("/assets/" + asset + "/segments"), A_MEMBER, null, null);
        assertThat(segs).hasSize(1);
        // 多语言译文原样保存，前端按界面语言选用
        assertThat(segs.get(0).path("translations").path("ar").asText()).isEqualTo("Zhang San يبلغ من السفينة");
        assertThat(segs.get(0).path("translations").path("zh").asText()).isEqualTo("Zhang San 从船上报告");
        JsonNode mentions = data(get("/assets/" + asset + "/mentions"), A_MEMBER, null, null);
        assertThat(mentions).hasSize(2);
        assertThat(mentions.toString()).contains("n:zhangsan", "id:mmsi:412345678");
        assertThat(admin.queryForObject("SELECT status FROM da_asset WHERE id = ?", String.class, asset)).isEqualTo("PROCESSED");

        // 同一任务重提：覆盖
        data(put("/assets/" + asset + "/machine-results/T1"), MODEL, "PUBLIC", machineResult("whisper-v1", "Zhang Wei"));
        JsonNode remention = data(get("/assets/" + asset + "/mentions"), A_MEMBER, null, null);
        assertThat(remention).hasSize(2);
        assertThat(remention.toString()).contains("Zhang Wei").doesNotContain("Zhang San");
        // 新任务：旧结果被取代但保留
        JsonNode r2 = data(put("/assets/" + asset + "/machine-results/T2"), MODEL, "PUBLIC", machineResult("whisper-v2", "Li Si"));
        assertThat(r2.path("superseded_tasks").toString()).contains("T1");
        assertThat(data(get("/assets/" + asset + "/segments"), A_MEMBER, null, null)).hasSize(1);
        assertThat(data(get("/assets/" + asset + "/segments").param("all", "true"), A_MEMBER, null, null)).hasSize(2);
        assertThat(events("data.machine.stored").stream().filter(e -> e.path("data").path("asset_id").asText().equals(asset))).hasSize(3);
        assertThat(admin.queryForObject("SELECT dims FROM da_embedding WHERE task_id = 'T2'", Integer.class)).isEqualTo(3);
        // 引用了不存在的提及
        Map<String, Object> bad = machineResult("whisper-v2", "X");
        bad.put("assertions", List.of(Map.of("subject_ref", "m1", "object_ref", "nope", "relation_type", "operated_by")));
        call(put("/assets/" + asset + "/machine-results/T3"), MODEL, "PUBLIC", bad, 400);
        // 业务组织不能写公共素材的结果
        call(put("/assets/" + asset + "/machine-results/T4"), MODEL, "ORG-A", machineResult("m", "x"), 404);

        // 处理记录：素材详情返回当前任务的步骤与网络；是否经外部处理由服务端根据步骤计算
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("processing").isNull()).isTrue();
        Map<String, Object> withSteps = machineResult("whisper-v3", "Zhou");
        withSteps.put("processing", Map.of("external", false, "steps", List.of(
                Map.of("step", "asr", "capability", "asr", "provider", "Tuling-ASR-v3-denoise", "model", "tuling-asrc-v3", "network", "INTERNAL"),
                Map.of("step", "translate", "capability", "translate", "provider", "DSv4flash-translate", "model", "xopdeepseekv4flash0731",
                        "network", "EXTERNAL"),
                // 内置提供方的名称是中文，带全角括号和顿号
                Map.of("step", "extract", "capability", "text.extract", "provider", "文档文本提取（纯文本、PDF、Word）", "model", "doc-extract",
                        "network", "INTERNAL"))));
        data(put("/assets/" + asset + "/machine-results/T5"), MODEL, "PUBLIC", withSteps);
        JsonNode proc = data(get("/assets/" + asset), A_MEMBER, null, null).path("processing");
        assertThat(proc.path("external").asBoolean()).isTrue();
        assertThat(proc.path("steps")).hasSize(3);
        assertThat(proc.path("steps").get(2).path("provider").asText()).isEqualTo("文档文本提取（纯文本、PDF、Word）");
        assertThat(proc.path("steps").get(1).path("provider").asText()).isEqualTo("DSv4flash-translate");
        withSteps.put("processing", Map.of("steps", List.of(Map.of("step", "asr", "network", "CLOUD"))));
        call(put("/assets/" + asset + "/machine-results/T6"), MODEL, "PUBLIC", withSteps, 400);
    }

    @Test
    void modelJobProgressDrivesAssetStatus() throws Exception {
        String asset = storedAsset("ORG-A", "Scanned brief", "body");
        Map<String, String> h = Map.of("event_id", "EVT-J1", "org_id", "ORG-A");
        assertThat(intake.handle(h, jobEvent("EVT-J1", asset, "RUNNING", null))).isTrue();
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("status").asText()).isEqualTo("PROCESSING");
        intake.handle(Map.of("event_id", "EVT-J2", "org_id", "ORG-A"), jobEvent("EVT-J2", asset, "FAILED", "NO_TEXT"));
        JsonNode failed = data(get("/assets/" + asset), A_MEMBER, null, null);
        assertThat(failed.path("status").asText()).isEqualTo("FAILED");
        assertThat(failed.path("status_reason").asText()).isEqualTo("NO_TEXT");
        // 重新处理：开始后回到处理中，成功写入后为已处理
        intake.handle(Map.of("event_id", "EVT-J3", "org_id", "ORG-A"), jobEvent("EVT-J3", asset, "RUNNING", null));
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("status").asText()).isEqualTo("PROCESSING");
        admin.update("UPDATE da_asset SET language = NULL WHERE id = ?", asset); // 上传时未选源语种
        data(put("/assets/" + asset + "/machine-results/JOB-J3"), MODEL, "ORG-A", machineResult("m", "Zhou"));
        JsonNode processed = data(get("/assets/" + asset), A_MEMBER, null, null);
        assertThat(processed.path("status").asText()).isEqualTo("PROCESSED");
        assertThat(processed.path("language").asText()).isEqualTo("en"); // 由识别出的段落语种补上
        // 已处理的素材再次处理失败：保留已处理状态（旧结果仍可用）
        intake.handle(Map.of("event_id", "EVT-J4", "org_id", "ORG-A"), jobEvent("EVT-J4", asset, "RUNNING", null));
        intake.handle(Map.of("event_id", "EVT-J5", "org_id", "ORG-A"), jobEvent("EVT-J5", asset, "FAILED", "ME-UNAVAIL-0002"));
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("status").asText()).isEqualTo("PROCESSED");
        // 其他服务的任务事件不影响素材
        String other = storedAsset("ORG-A", "Other", "body");
        Map<String, Object> d = new LinkedHashMap<>(Map.of("task_id", "T-X", "type", "biz.fusion", "status", "FAILED", "asset_id", other));
        assertThat(intake.handle(Map.of("event_id", "EVT-J6", "org_id", "ORG-A"),
                event("EVT-J6", "task.status-changed", "basira-biz", "ORG-A", d))).isFalse();
        assertThat(data(get("/assets/" + other), A_MEMBER, null, null).path("status").asText()).isEqualTo("STORED");
    }

    @Test
    void assetsAreArchivedAndRestored() throws Exception {
        String body = "%PDF-1.4 archive me " + System.nanoTime();
        JsonNode t = data(post("/assets"), SOURCE, "ORG-A", uploadAsset("归档测试.pdf"));
        String id = t.path("id").asText();
        upload(t.path("upload_url").asText(), body);
        Map<String, Object> archive = Map.of("reason", "测试数据清理", "actor_id", "ACC-A1");
        // 上传中不能归档；只有被授权的服务身份能归档，其他组织的素材不存在
        call(post("/assets/" + id + "/archive"), BIZ, "ORG-A", archive, 409);
        data(post("/assets/" + id + "/complete"), SOURCE, "ORG-A", Map.of());
        call(post("/assets/" + id + "/archive"), SOURCE, "ORG-A", archive, 403);
        call(post("/assets/" + id + "/archive"), BIZ, "ORG-B", archive, 404);
        call(post("/assets/" + id + "/archive"), BIZ, "ORG-A", Map.of("actor_id", "ACC-A1"), 400); // 必须写原因

        JsonNode a = data(post("/assets/" + id + "/archive"), BIZ, "ORG-A", archive);
        assertThat(a.path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(a.path("archive_reason").asText()).isEqualTo("测试数据清理");
        assertThat(a.path("archived_by").asText()).isEqualTo("ACC-A1");
        assertThat(data(post("/assets/" + id + "/archive"), BIZ, "ORG-A", archive).path("status").asText()).isEqualTo("ARCHIVED"); // 重复调用
        assertThat(events("data.asset.archived")).anyMatch(e -> e.path("data").path("asset_id").asText().equals(id));
        // 默认列表不含已归档；按“已归档”筛选能看到；详情仍可读
        assertThat(data(get("/assets").param("source_type", "document"), A_MEMBER, null, null).path("items").toString()).doesNotContain(id);
        assertThat(data(get("/assets").param("source_type", "document").param("status", "ARCHIVED"), A_MEMBER, null, null)
                .path("items").toString()).contains(id);
        assertThat(data(get("/assets/" + id), A_MEMBER, null, null).path("status").asText()).isEqualTo("ARCHIVED");
        // 不能写入新的处理结果
        call(put("/assets/" + id + "/machine-results/JOB-ARC1"), MODEL, "ORG-A", machineResult("m", "Zhou"), 404);

        // 归档后可以再上传同一文件（不算重复）；这时旧的那份不能恢复
        JsonNode t2 = data(post("/assets"), SOURCE, "ORG-A", uploadAsset("归档测试-再传.pdf"));
        upload(t2.path("upload_url").asText(), body);
        assertThat(data(post("/assets/" + t2.path("id").asText() + "/complete"), SOURCE, "ORG-A", Map.of()).path("status").asText())
                .isEqualTo("STORED");
        call(post("/assets/" + id + "/restore"), BIZ, "ORG-A", Map.of("actor_id", "ACC-A1"), 409);
        // 新的那份归档后，旧的可以恢复，回到归档前的状态
        data(post("/assets/" + t2.path("id").asText() + "/archive"), BIZ, "ORG-A", archive);
        JsonNode r = data(post("/assets/" + id + "/restore"), BIZ, "ORG-A", Map.of("actor_id", "ACC-A1"));
        assertThat(r.path("status").asText()).isEqualTo("STORED");
        assertThat(r.has("archive_reason")).isFalse();
        assertThat(data(get("/assets").param("source_type", "document"), A_MEMBER, null, null).path("items").toString()).contains(id);

        // 已处理的素材归档后恢复为已处理；处理中的素材不能归档
        String done = storedAsset("ORG-A", "Processed", "body");
        data(put("/assets/" + done + "/machine-results/JOB-ARC2"), MODEL, "ORG-A", machineResult("m", "Zhou"));
        data(post("/assets/" + done + "/archive"), BIZ, "ORG-A", archive);
        assertThat(data(post("/assets/" + done + "/restore"), BIZ, "ORG-A", Map.of("actor_id", "ACC-A1")).path("status").asText())
                .isEqualTo("PROCESSED");
        String running = storedAsset("ORG-A", "Running", "body");
        intake.handle(Map.of("event_id", "EVT-ARC1", "org_id", "ORG-A"), jobEvent("EVT-ARC1", running, "RUNNING", null));
        call(post("/assets/" + running + "/archive"), BIZ, "ORG-A", archive, 409);
    }

    String jobEvent(String id, String asset, String status, String error) throws Exception {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("task_id", "JOB-" + id);
        d.put("type", "model.pipeline");
        d.put("status", status);
        d.put("asset_id", asset);
        if (error != null) {
            d.put("error_code", error);
        }
        return event(id, "task.status-changed", "basira-model", "ORG-A", d);
    }

    @Test
    void speakersAndVoiceCandidatesAreStoredOutsideMentions() throws Exception {
        String asset = storedAsset("ORG-A", "Call recording", "body");
        Map<String, Object> m = machineResult("asr-v1", "Wang");
        m.put("speakers", List.of(
                Map.of("label", "S1", "total_ms", 3000, "segment_count", 1, "candidates",
                        List.of(Map.of("voiceprint_id", "VP-1", "entity_id", "ENT-9", "label", "Wang Wu", "score", 0.87123))),
                Map.of("label", "S2", "total_ms", 1000, "segment_count", 1)));
        data(put("/assets/" + asset + "/machine-results/SPK-T1"), MODEL, "ORG-A", m);
        JsonNode sp = data(get("/assets/" + asset + "/speakers"), A_MEMBER, null, null);
        assertThat(sp).hasSize(2);
        assertThat(sp.get(0).path("candidates").get(0).path("score").asDouble()).isEqualTo(0.8712);
        assertThat(sp.get(1).path("candidates")).isEmpty();
        // 候选不是实体提及
        assertThat(data(get("/assets/" + asset + "/mentions"), A_MEMBER, null, null).toString()).doesNotContain("Wang Wu");
        // 其他组织看不到
        call(get("/assets/" + asset + "/speakers"), B_MEMBER, null, null, 404);

        // 新任务取代旧的说话人
        data(put("/assets/" + asset + "/machine-results/SPK-T2"), MODEL, "ORG-A", machineResult("asr-v2", "Wang"));
        assertThat(data(get("/assets/" + asset + "/speakers"), A_MEMBER, null, null)).isEmpty();
        assertThat(data(get("/assets/" + asset + "/speakers").param("all", "true"), A_MEMBER, null, null)).hasSize(2);
        // 校验：重复的标签、相似度越界
        Map<String, Object> bad = machineResult("asr-v3", "x");
        bad.put("speakers", List.of(Map.of("label", "S1"), Map.of("label", "S1")));
        call(put("/assets/" + asset + "/machine-results/SPK-T3"), MODEL, "ORG-A", bad, 400);
        bad.put("speakers", List.of(Map.of("label", "S1", "candidates", List.of(Map.of("voiceprint_id", "V", "score", 1.5)))));
        call(put("/assets/" + asset + "/machine-results/SPK-T3"), MODEL, "ORG-A", bad, 400);
    }

    @Test
    void speakerIdentityWritesGraphEvidenceAndRevokeVoidsIt() throws Exception {
        String asset = storedAsset("ORG-A", "Radio call", "body");
        JsonNode ents = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(entity("f", "person", "Falcon", Map.of(), Map.of()), entity("v", "person", "Viper", Map.of(), Map.of())),
                List.of(), List.of())).path("entities");
        String falcon = ents.get(0).path("id").asText();
        String viper = ents.get(1).path("id").asText();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model_name", "asr");
        m.put("model_version", "v1");
        m.put("segments", List.of(
                Map.of("seq", 0, "start_ms", 0, "end_ms", 2000, "text", "Viper, this is Falcon.", "language", "en", "speaker_label", "S1"),
                Map.of("seq", 1, "start_ms", 2000, "end_ms", 4000, "text", "Falcon, in position.", "language", "en", "speaker_label", "S2"),
                Map.of("seq", 2, "start_ms", 4000, "end_ms", 6000, "text", "Launch now.", "language", "en", "speaker_label", "S1")));
        m.put("mentions", List.of());
        m.put("assertions", List.of());
        m.put("embeddings", List.of());
        m.put("speakers", List.of(
                Map.of("label", "S1", "total_ms", 4000, "segment_count", 2, "candidates",
                        List.of(Map.of("voiceprint_id", "VP-F", "entity_id", falcon, "label", "Falcon", "score", 0.95))),
                Map.of("label", "S2", "total_ms", 2000, "segment_count", 1, "candidates",
                        List.of(Map.of("voiceprint_id", "VP-V", "entity_id", viper, "label", "Viper", "score", 0.93)))));
        data(put("/assets/" + asset + "/machine-results/SPI-T1"), MODEL, "ORG-A", m);
        String s1 = "/assets/" + asset + "/speakers/S1/identity";
        String s2 = "/assets/" + asset + "/speakers/S2/identity";
        Map<String, Object> ok = Map.of("entity_id", falcon, "reason", "听过原声", "actor_id", "ACC-1", "source_family", "sigint");

        // 校验：只能确认该说话人的候选；原因、操作人、来源类别必填；其他组织 404；用户令牌不能直接写
        call(put(s1), BIZ, "ORG-A", Map.of("entity_id", viper, "reason", "r", "actor_id", "ACC-1", "source_family", "sigint"), 400);
        call(put(s1), BIZ, "ORG-A", Map.of("entity_id", falcon, "actor_id", "ACC-1", "source_family", "sigint"), 400);
        call(put(s1), BIZ, "ORG-A", Map.of("entity_id", falcon, "reason", "r", "actor_id", "ACC-1"), 400);
        call(put(s1), BIZ, "ORG-A", Map.of("entity_id", falcon, "reason", "r", "actor_id", "ACC-1", "source_family", "radio"), 400);
        call(put(s1), BIZ, "ORG-B", ok, 404);
        call(put(s1), A_MEMBER, null, ok, 403);

        // 确认 S1 → Falcon：写入 Falcon 的证据（该说话人的发言），还没有关系
        JsonNode c1 = data(put(s1), BIZ, "ORG-A", ok);
        assertThat(c1.path("entity_label").asText()).isEqualTo("Falcon");
        assertThat(c1.path("graph").path("evidence_ids")).hasSize(1);
        assertThat(c1.path("graph").path("relations")).isEmpty();
        call(put(s1), BIZ, "ORG-A", ok, 409);
        JsonNode fe = data(get("/lineage/entity/" + falcon), A_MEMBER, null, null).path("evidence");
        assertThat(fe).hasSize(1);
        assertThat(fe.get(0).path("asset_id").asText()).isEqualTo(asset);
        assertThat(fe.get(0).path("source_family").asText()).isEqualTo("sigint");
        assertThat(fe.get(0).path("snippet").asText()).contains("S1", "Falcon", "Viper, this is Falcon.", "Launch now.");
        assertThat(data(get("/graph/entities/" + falcon), A_MEMBER, null, null).path("evidence_count").asInt()).isEqualTo(1);

        // 确认 S2 → Viper：Viper 的证据 + Falcon—Viper 通联候选关系及其证据
        JsonNode c2 = data(put(s2), BIZ, "ORG-A", Map.of("entity_id", viper, "reason", "自报呼号", "actor_id", "ACC-1",
                "source_family", "sigint"));
        assertThat(c2.path("graph").path("evidence_ids")).hasSize(2);
        assertThat(c2.path("graph").path("relations")).hasSize(1);
        JsonNode rel = c2.path("graph").path("relations").get(0);
        String relId = rel.path("id").asText();
        JsonNode relView = data(get("/graph/relations/" + relId), A_MEMBER, null, null);
        assertThat(relView.path("type").asText()).isEqualTo("communicates_with");
        assertThat(relView.path("tier").asText()).isEqualTo("CANDIDATE");
        assertThat(relView.path("evidence_count").asInt()).isEqualTo(1);
        JsonNode ag = data(get("/assets/" + asset + "/graph"), A_MEMBER, null, null);
        assertThat(ag.path("relations").toString()).contains(relId);

        // 撤销 S1：Falcon 的证据、关系证据作废（不删除）；关系没有其他有效证据 → 已撤销；Viper 的证据保留
        JsonNode r1 = data(post(s1 + ":revoke"), BIZ, "ORG-A", Map.of("reason", "认错了", "actor_id", "ACC-2"));
        assertThat(r1.path("voided_evidence_ids")).hasSize(2);
        assertThat(data(get("/lineage/entity/" + falcon), A_MEMBER, null, null).path("evidence")).isEmpty();
        assertThat(data(get("/graph/entities/" + falcon), A_MEMBER, null, null).path("evidence_count").asInt()).isZero();
        JsonNode relAfter = data(get("/graph/relations/" + relId), A_MEMBER, null, null);
        assertThat(relAfter.path("evidence_count").asInt()).isZero();
        assertThat(relAfter.path("state").asText()).isEqualTo("revoked");
        assertThat(data(get("/lineage/entity/" + viper), A_MEMBER, null, null).path("evidence")).hasSize(1);
        assertThat(data(get("/assets/" + asset + "/graph"), A_MEMBER, null, null).path("relations").toString()).doesNotContain(relId);
        Integer voided = admin.queryForObject("SELECT count(*) FROM gr_evidence WHERE voided_at IS NOT NULL AND voided_by = 'ACC-2'"
                + " AND asset_id = ?", Integer.class, asset);
        assertThat(voided).isEqualTo(2);

        // 再次确认 S1：生成新的关系（旧关系已撤销）；撤销 S2 时作废对方确认时生成的关系证据
        JsonNode c3 = data(put(s1), BIZ, "ORG-A", ok);
        assertThat(c3.path("graph").path("relations")).hasSize(1);
        String rel2 = c3.path("graph").path("relations").get(0).path("id").asText();
        assertThat(rel2).isNotEqualTo(relId);
        data(post(s2 + ":revoke"), BIZ, "ORG-A", Map.of("reason", "x", "actor_id", "ACC-2"));
        assertThat(data(get("/graph/relations/" + rel2), A_MEMBER, null, null).path("state").asText()).isEqualTo("revoked");
        assertThat(data(get("/lineage/entity/" + falcon), A_MEMBER, null, null).path("evidence")).hasSize(1);
    }

    @Test
    void transcriptRevisionsAreValidatedAndReprocessingVoidsOnlyMachineEvidence() throws Exception {
        String content = "audio-" + System.nanoTime();
        Map<String, Object> meta = textAsset(Digests.sha256Hex(content.getBytes(StandardCharsets.UTF_8)), "Radio net");
        meta.put("source_type", "audio");
        meta.put("mime_type", "audio/wav");
        JsonNode t = data(post("/assets"), SOURCE, "ORG-A", meta);
        upload(t.path("upload_url").asText(), content);
        data(post("/assets/" + t.path("id").asText() + "/complete"), SOURCE, "ORG-A", Map.of());
        String asset = t.path("id").asText();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model_name", "pipeline:audio.default");
        m.put("model_version", "v2/ontology-1");
        m.put("segments", List.of(
                Map.of("seq", 0, "start_ms", 0, "end_ms", 2000, "text", "Viper this is Falkon.", "language", "en", "speaker_label", "S1"),
                Map.of("seq", 1, "start_ms", 2000, "end_ms", 4000, "text", "Falcon in position.", "language", "en", "speaker_label", "S2"),
                Map.of("seq", 2, "start_ms", 4000, "end_ms", 6000, "text", "Launch now.", "language", "en", "speaker_label", "S2")));
        m.put("mentions", List.of());
        m.put("assertions", List.of());
        m.put("embeddings", List.of());
        m.put("speakers", List.of(Map.of("label", "S1", "segment_count", 1), Map.of("label", "S2", "segment_count", 2)));
        data(put("/assets/" + asset + "/machine-results/TRV-T1"), MODEL, "ORG-A", m);
        JsonNode segs = data(get("/assets/" + asset + "/segments"), A_MEMBER, null, null);
        // 融合写入的机器证据（默认类别），分析员手工添加的证据
        JsonNode g = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(entity("f", "person", "Falkon", Map.of(), Map.of()), entity("v", "person", "Viper", Map.of(), Map.of())),
                List.of(),
                List.of(Map.of("entity", Map.of("ref", "f"), "asset_id", asset, "segment_id", segs.get(0).path("id").asText(),
                                "source_family", "sigint", "snippet", "Falkon"),
                        Map.of("entity", Map.of("ref", "v"), "asset_id", asset, "segment_id", segs.get(0).path("id").asText(),
                                "source_family", "sigint", "snippet", "Viper", "kind", "manual"))));
        String falkon = g.path("entities").get(0).path("id").asText();
        String viper = g.path("entities").get(1).path("id").asText();
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(), List.of(Map.of("entity", Map.of("id", viper),
                "asset_id", asset, "source_family", "sigint", "kind", "robot"))), 400);

        String path = "/assets/" + asset + "/transcript";
        call(get(path), A_MEMBER, null, null, 404);
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("transcript_version").asInt()).isZero();
        Map<String, Object> fix = Map.of("seq", 0, "text", "Viper, this is Falcon.");
        // 校验：原因、版本、段号、说话人只能是本录音已有的、没有改动、空文字；只有业务服务能写
        call(post(path), BIZ, "ORG-A", Map.of("edits", List.of(fix), "expected_version", 0, "actor_id", "ACC-1"), 400);
        call(post(path), BIZ, "ORG-A", Map.of("edits", List.of(fix), "expected_version", 1, "reason", "r", "actor_id", "ACC-1"), 409);
        call(post(path), BIZ, "ORG-A", Map.of("edits", List.of(Map.of("seq", 9, "text", "x")), "expected_version", 0, "reason", "r", "actor_id", "ACC-1"), 400);
        call(post(path), BIZ, "ORG-A", Map.of("edits", List.of(Map.of("seq", 1, "speaker_label", "S9")), "expected_version", 0, "reason", "r", "actor_id", "ACC-1"), 400);
        call(post(path), BIZ, "ORG-A", Map.of("edits", List.of(Map.of("seq", 2, "text", "Launch now.")), "expected_version", 0, "reason", "r", "actor_id", "ACC-1"), 400);
        call(post(path), BIZ, "ORG-A", Map.of("edits", List.of(Map.of("seq", 2, "text", "  ")), "expected_version", 0, "reason", "r", "actor_id", "ACC-1"), 400);
        call(post(path), SOURCE, "ORG-A", Map.of("edits", List.of(fix), "expected_version", 0, "reason", "r", "actor_id", "ACC-1"), 403);
        call(post(path), BIZ, "ORG-B", Map.of("edits", List.of(fix), "expected_version", 0, "reason", "r", "actor_id", "ACC-1"), 404);

        JsonNode r1 = data(post(path), BIZ, "ORG-A", Map.of("edits", List.of(fix, Map.of("seq", 1, "speaker_label", "S1")),
                "expected_version", 0, "reason", "呼号听错了", "actor_id", "ACC-1"));
        assertThat(r1.path("version").asInt()).isEqualTo(1);
        assertThat(r1.path("changed_seqs").toString()).isEqualTo("[0,1]");
        assertThat(r1.path("segments").get(0).path("text").asText()).isEqualTo("Viper, this is Falcon.");
        assertThat(r1.path("segments").get(1).path("speaker_label").asText()).isEqualTo("S1");
        assertThat(r1.path("segments").get(1).path("start_ms").asInt()).isEqualTo(2000);
        JsonNode r2 = data(post(path), BIZ, "ORG-A", Map.of("edits", List.of(Map.of("seq", 2, "text", "Launch at once.")),
                "expected_version", 1, "reason", "补正", "actor_id", "ACC-2"));
        assertThat(r2.path("version").asInt()).isEqualTo(2);
        assertThat(r2.path("edited_seqs").toString()).isEqualTo("[0,1,2]");
        assertThat(r2.path("segments").get(0).path("text").asText()).isEqualTo("Viper, this is Falcon.");
        assertThat(data(get(path), A_MEMBER, null, null).path("created_by").asText()).isEqualTo("ACC-2");
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("transcript_version").asInt()).isEqualTo(2);

        // 按修订重新处理：旧结果的机器证据作废，手工证据保留；修订仍有效
        m.put("model_name", "pipeline:audio.edited");
        data(put("/assets/" + asset + "/machine-results/TRV-T2"), MODEL, "ORG-A", m);
        assertThat(data(get("/lineage/entity/" + falkon), A_MEMBER, null, null).path("evidence")).isEmpty();
        assertThat(data(get("/lineage/entity/" + viper), A_MEMBER, null, null).path("evidence")).hasSize(1);
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("transcript_version").asInt()).isEqualTo(2);
        // 明确重新转写：修订失效
        m.put("model_name", "pipeline:audio.default");
        data(put("/assets/" + asset + "/machine-results/TRV-T3"), MODEL, "ORG-A", m);
        assertThat(data(get("/assets/" + asset), A_MEMBER, null, null).path("transcript_version").asInt()).isZero();
        call(get(path), A_MEMBER, null, null, 404);
        // 不是音频：不能修订
        String news = storedAsset("ORG-A", "Not audio", "body");
        call(post("/assets/" + news + "/transcript"), BIZ, "ORG-A", Map.of("edits", List.of(fix), "expected_version", 0,
                "reason", "r", "actor_id", "ACC-1"), 400);
    }

    // ================================================================ 图谱

    @Test
    void graphWritesAreValidatedAgainstOntology() throws Exception {
        String asset = storedAsset("ORG-A", "Ship report", "body");
        Map<String, Object> change = changes(
                List.of(entity("v", "vessel", "Ocean Star", Map.of("mmsi", "412 345 678"), Map.of("flag", "CN", "tonnage", 5000)),
                        entity("u", "unit", "Fleet 7", Map.of(), Map.of())),
                List.of(relation("r", "v", "operated_by", "u")),
                List.of(Map.of("relation", Map.of("ref", "r"), "asset_id", asset, "source_family", "osint", "snippet", "...")));
        JsonNode out = data(post("/graph/changes"), BIZ, "ORG-A", change);
        String vessel = out.path("entities").get(0).path("id").asText();
        String rel = out.path("relations").get(0).path("id").asText();
        assertThat(out.path("evidence_ids")).hasSize(1);
        JsonNode e = data(get("/graph/entities/" + vessel), A_MEMBER, null, null);
        assertThat(e.path("identifiers").path("mmsi").asText()).isEqualTo("412345678");
        assertThat(e.path("match_keys").toString()).contains("id:mmsi:412345678", "n:oceanstar");
        assertThat(e.path("tier").asText()).isEqualTo("CANDIDATE");
        assertThat(e.path("ontology_version").asInt()).isEqualTo(1);

        // 强识别码在组织内唯一（评审 Z10）：本组织另一个实体不能再用同一个 MMSI；其他组织不受影响
        JsonNode taken = call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("y", "vessel", "Other Ship",
                Map.of("mmsi", "412-345-678"), Map.of())), List.of(), List.of()), 409);
        assertThat(taken.toString()).contains("DATA-CONFLICT-0002").contains(vessel);
        data(post("/graph/changes"), BIZ, "ORG-B", changes(List.of(entity("y", "vessel", "Ocean Star", Map.of("mmsi", "412345678"), Map.of())),
                List.of(), List.of()));
        // 本体校验
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("x", "platform", "abstract", Map.of(), Map.of())), List.of(), List.of()), 400);
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("x", "vessel", "bad", Map.of("mmsi", "12"), Map.of())), List.of(), List.of()), 400);
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("x", "vessel", "bad", Map.of(), Map.of("flag", "XX"))), List.of(), List.of()), 400);
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("x", "vessel", "bad", Map.of(), Map.of("color", "red"))), List.of(), List.of()), 400);
        Map<String, Object> wrongEnds = changes(List.of(), List.of(Map.of("ref", "r", "source", Map.of("id", vessel),
                "target", Map.of("id", vessel), "type", "operated_by")), List.of());
        call(post("/graph/changes"), BIZ, "ORG-A", wrongEnds, 400);
        Map<String, Object> notTemporal = changes(List.of(entity("u2", "unit", "U2", Map.of(), Map.of())),
                List.of(Map.of("ref", "r", "source", Map.of("id", vessel), "target", Map.of("ref", "u2"), "type", "operated_by",
                        "valid_from", "2026-01-01T00:00:00Z")), List.of());
        JsonNode err = call(post("/graph/changes"), BIZ, "ORG-A", notTemporal, 400);
        assertThat(err.path("code").asText()).isEqualTo("DATA-VALID-0002");
        // 整批拒绝：上面失败的批次没有留下 U2
        assertThat(admin.queryForObject("SELECT count(*) FROM gr_entity WHERE label = 'U2'", Integer.class)).isZero();
        // 别名归一：org → organization；互逆关系按正向存储
        JsonNode inv = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(entity("hq", "org", "HQ", Map.of(), Map.of()), entity("u3", "unit", "Brigade 3", Map.of(), Map.of())),
                List.of(relation("c", "hq", "commands", "u3")), List.of()));
        String relC = inv.path("relations").get(0).path("id").asText();
        JsonNode stored = data(get("/graph/relations/" + relC), A_MEMBER, null, null);
        assertThat(stored.path("type").asText()).isEqualTo("subordinate_of");
        assertThat(stored.path("source_entity_id").asText()).isEqualTo(inv.path("entities").get(1).path("id").asText());

        // 版本：修改要带 expected_version，不一致整批拒绝
        Map<String, Object> upd = new LinkedHashMap<>(Map.of("id", rel, "expected_version", 1, "corroboration_strength", "mid"));
        JsonNode u1 = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(upd), List.of()));
        assertThat(u1.path("relations").get(0).path("version").asInt()).isEqualTo(2);
        JsonNode conflict = call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(upd), List.of()), 409);
        assertThat(conflict.path("code").asText()).isEqualTo("DATA-CONFLICT-0001");
        JsonNode versions = data(get("/graph/relations/" + rel + "/versions"), A_MEMBER, null, null);
        assertThat(versions).hasSize(2);
        assertThat(versions.get(0).path("diff").path("corroboration_strength").toString()).isEqualTo("[null,\"mid\"]");
        assertThat(events("data.graph.changed")).isNotEmpty();

        // 证据不能引用其他组织的素材
        String bAsset = storedAsset("ORG-B", "B memo", "body");
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(),
                List.of(Map.of("relation", Map.of("id", rel), "asset_id", bAsset, "source_family", "osint"))), 404);
        // B 看不到 A 的图谱
        call(get("/graph/entities/" + vessel), B_MEMBER, null, null, 404);
    }

    @Test
    void publicGraphIsSharedReadOnlyAndNeverTrusted() throws Exception {
        String pubAsset = storedAsset("PUBLIC", "Public news", "body");
        JsonNode pub = data(post("/graph/changes"), BIZ, "PUBLIC", changes(
                List.of(entity("p1", "vessel", "Sea Hawk", Map.of("mmsi", "200000001"), Map.of()),
                        entity("p2", "vessel", "Sea Hawk II", Map.of(), Map.of()),
                        entity("o", "organization", "Shipping Co", Map.of(), Map.of())),
                List.of(relation("pr", "p2", "operated_by", "o")),
                List.of(Map.of("relation", Map.of("ref", "pr"), "asset_id", pubAsset, "source_family", "osint"))));
        String p1 = pub.path("entities").get(0).path("id").asText();
        String p2 = pub.path("entities").get(1).path("id").asText();
        String pr = pub.path("relations").get(0).path("id").asText();

        // 组织只读公共对象
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", pr, "expected_version", 1, "state", "denied")),
                List.of()), 403);
        // 公共图谱不能提升
        call(post("/graph/promote"), BIZ, "PUBLIC", Map.of("approval_id", "APR-1", "reason", "x", "relations", List.of(Map.of("id", pr, "expected_version", 1))), 403);
        // 公共证据只能是公共素材
        String aAsset = storedAsset("ORG-A", "Org memo", "body");
        call(post("/graph/changes"), BIZ, "PUBLIC", changes(List.of(), List.of(),
                List.of(Map.of("relation", Map.of("id", pr), "asset_id", aAsset, "source_family", "osint"))), 404);

        // 组织实体关联公共实体；关系采纳
        JsonNode org = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(link("mine", "vessel", "Our Sea Hawk", p2)),
                List.of(Map.of("ref", "ad", "source", Map.of("id", p2), "target", Map.of("id", pub.path("entities").get(2).path("id").asText()),
                        "type", "operated_by", "adopted_from", pr)),
                List.of()));
        String mine = org.path("entities").get(0).path("id").asText();
        String adopted = org.path("relations").get(0).path("id").asText();

        // 研判结论以公共关系为依据；公共关系变化时向 A 发出依据变化事件
        String asm = data(post("/assessments"), BIZ, "ORG-A", Map.of("title", "Sea Hawk operator", "statement", "...",
                "reason", "create", "author_id", "A-M1", "state", "analyst_confirmed",
                "basis", List.of(Map.of("type", "relation", "id", pr),
                        Map.of("type", "relation", "id", adopted)))).path("id").asText();
        data(post("/graph/changes"), BIZ, "PUBLIC", changes(List.of(),
                List.of(Map.of("id", pr, "expected_version", 1, "corroboration_strength", "weak")), List.of()));
        List<JsonNode> basis = events("data.assessment.basis-changed").stream()
                .filter(x -> x.path("data").path("assessment_id").asText().equals(asm)).toList();
        assertThat(basis).hasSize(1);
        assertThat(basis.get(0).path("org_id").asText()).isEqualTo("ORG-A");
        assertThat(basis.get(0).path("data").path("author_id").asText()).isEqualTo("A-M1");
        JsonNode a = data(get("/assessments/" + asm), A_MEMBER, null, null);
        assertThat(a.path("basis_changed")).hasSize(1);
        // B 看不到 A 的结论
        call(get("/assessments/" + asm), B_MEMBER, null, null, 404);
        // 列表：按标题查找；只列本组织
        assertThat(data(get("/assessments?q=hawk"), A_MEMBER, null, null).toString()).contains(asm, "Sea Hawk operator");
        assertThat(data(get("/assessments?q=" + asm), A_MEMBER, null, null).toString()).contains(asm);
        assertThat(data(get("/assessments?q=nothing-like-this"), A_MEMBER, null, null)).isEmpty();
        assertThat(data(get("/assessments"), B_MEMBER, null, null).toString()).doesNotContain(asm);

        // 提升结论：依据中的本组织关系和两端的本组织实体一并提升；公共关系和公共实体保持候选
        // 待确认的结论不能被提升（评审 Z32）
        String pending = data(post("/assessments"), BIZ, "ORG-A", Map.of("title", "未确认的判断", "statement", "...",
                "reason", "create", "author_id", "A-M1", "basis", List.of(Map.of("type", "relation", "id", adopted))))
                .path("id").asText();
        call(post("/graph/promote"), BIZ, "ORG-A", Map.of("approval_id", "APR-8", "reason", "published",
                "assessments", List.of(Map.of("id", pending, "expected_version", 1))), 409);
        // include_basis=false（决策 2 方案 C）：只采纳结论本身，依据保持候选
        String only = data(post("/assessments"), BIZ, "ORG-A", Map.of("title", "只采纳结论", "statement", "...",
                "reason", "create", "author_id", "A-M1", "state", "analyst_confirmed",
                "basis", List.of(Map.of("type", "relation", "id", adopted)))).path("id").asText();
        JsonNode onlyOut = data(post("/graph/promote"), BIZ, "ORG-A", Map.of("approval_id", "APR-8B", "reason", "approved",
                "include_basis", false, "assessments", List.of(Map.of("id", only, "expected_version", 1))));
        assertThat(onlyOut.path("promoted").toString()).contains(only).doesNotContain(adopted);
        assertThat(data(get("/graph/relations/" + adopted), A_MEMBER, null, null).path("tier").asText()).isEqualTo("CANDIDATE");
        JsonNode promoted = data(post("/graph/promote"), BIZ, "ORG-A", Map.of("approval_id", "APR-9", "reason", "approved",
                "assessments", List.of(Map.of("id", asm, "expected_version", 1))));
        assertThat(promoted.path("promoted").toString()).contains(adopted, asm).doesNotContain(pr);
        assertThat(data(get("/graph/relations/" + adopted), A_MEMBER, null, null).path("tier").asText()).isEqualTo("TRUSTED");
        assertThat(data(get("/graph/relations/" + pr), A_MEMBER, null, null).path("tier").asText()).isEqualTo("CANDIDATE");
        JsonNode verified = data(get("/assessments/" + asm), A_MEMBER, null, null);
        assertThat(verified.path("state").asText()).isEqualTo("verified");
        assertThat(verified.path("basis_changed")).isEmpty();
        assertThat(events("data.graph.promoted")).isNotEmpty();
        // 可信对象没有审批单号不能修改
        int ver = data(get("/graph/relations/" + adopted), A_MEMBER, null, null).path("version").asInt();
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", adopted, "expected_version", ver,
                "description", "edit")), List.of()), 409);

        // 可信降级（评审 Z31）：只由业务服务调用；关系回到候选层、状态回到分析员确认，以它为依据的结论标记依据变化
        call(post("/graph/demote"), A_MEMBER, null, Map.of("type", "relation", "id", adopted, "expected_version", ver,
                "reason", "x"), 403);
        call(post("/graph/demote"), BIZ, "ORG-A", Map.of("type", "relation", "id", adopted, "expected_version", ver), 400);
        JsonNode dem = data(post("/graph/demote"), BIZ, "ORG-A", Map.of("type", "relation", "id", adopted, "expected_version", ver,
                "reason", "source discredited", "approval_id", "APR-DEM1"));
        assertThat(dem.path("demoted").path("object_id").asText()).isEqualTo(adopted);
        JsonNode demoted = data(get("/graph/relations/" + adopted), A_MEMBER, null, null);
        assertThat(demoted.path("tier").asText()).isEqualTo("CANDIDATE");
        assertThat(demoted.path("state").asText()).isEqualTo("analyst_confirmed");
        assertThat(events("data.graph.demoted").toString()).contains(adopted, "APR-DEM1");
        assertThat(data(get("/assessments/" + asm), A_MEMBER, null, null).path("basis_changed")).isNotEmpty();
        call(post("/graph/demote"), BIZ, "ORG-A", Map.of("type", "relation", "id", adopted,
                "expected_version", demoted.path("version").asInt(), "reason", "again"), 409);
        // 已核实的结论降回分析员确认
        int av = data(get("/assessments/" + asm), A_MEMBER, null, null).path("version").asInt();
        data(post("/graph/demote"), BIZ, "ORG-A", Map.of("type", "assessment", "id", asm, "expected_version", av,
                "reason", "basis discredited", "approval_id", "APR-DEM2"));
        assertThat(data(get("/assessments/" + asm), A_MEMBER, null, null).path("state").asText()).isEqualTo("analyst_confirmed");

        // 公共实体合并：组织的关联解析到保留的实体
        JsonNode merged = data(post("/graph/entities/" + p1 + "/merge"), BIZ, "PUBLIC", Map.of("merge_ids", List.of(p2),
                "expected_version", 1, "reason", "same ship"));
        assertThat(merged.path("merged_ids").toString()).contains(p2);
        assertThat(data(get("/graph/entities/" + mine), A_MEMBER, null, null).path("public_entity_id").asText()).isEqualTo(p1);
        JsonNode keep = data(get("/graph/entities/" + p1), A_MEMBER, null, null);
        assertThat(keep.path("aliases").toString()).contains("Sea Hawk II");
        assertThat(keep.path("curated").asBoolean()).isTrue();
        assertThat(data(get("/graph/relations/" + pr), A_MEMBER, null, null).path("source_entity_id").asText()).isEqualTo(p1);

        // 消歧：按名称或识别码找到公共实体；识别码命中排前
        JsonNode resolved = data(get("/graph/resolve").param("keys", "id:mmsi:200000001").param("names", "Sea Hawk II"),
                A_MEMBER, null, null);
        assertThat(resolved.get(0).path("entity").path("id").asText()).isEqualTo(p1);
        assertThat(resolved.get(0).path("identifier_match").asBoolean()).isTrue();

        // 拆分错误合并：按合并记录恢复被合并实体、别名、关系两端
        JsonNode merges = data(get("/graph/entities/" + p1 + "/merges"), A_MEMBER, null, null);
        assertThat(merges).isEmpty(); // 合并记录只有公共组织可见
        JsonNode pubMerges = data(get("/graph/entities/" + p1 + "/merges"), BIZ, "PUBLIC", null);
        assertThat(pubMerges.get(0).path("merged_id").asText()).isEqualTo(p2);
        assertThat(pubMerges.get(0).path("aliases_added").toString()).contains("Sea Hawk II");
        assertThat(pubMerges.get(0).has("evidence_after")).isTrue();
        assertThat(pubMerges.get(0).has("relations_after")).isTrue();
        int keepVer = data(get("/graph/entities/" + p1), BIZ, "PUBLIC", null).path("version").asInt();
        call(post("/graph/entities/" + p1 + "/split"), BIZ, "ORG-A", Map.of("merged_id", p2, "expected_version", keepVer,
                "reason", "x"), 403);
        JsonNode split = data(post("/graph/entities/" + p1 + "/split"), BIZ, "PUBLIC", Map.of("merged_id", p2,
                "expected_version", keepVer, "reason", "different ships"));
        assertThat(split.path("split_id").asText()).isEqualTo(p2);
        assertThat(split.path("relations_restored").asInt()).isEqualTo(1);
        assertThat(split.path("left_behind").has("evidence")).isTrue();
        JsonNode back = data(get("/graph/entities/" + p2), A_MEMBER, null, null);
        assertThat(back.path("state").asText()).isNotEqualTo("merged");
        assertThat(back.path("merged_into").isNull()).isTrue();
        assertThat(data(get("/graph/entities/" + p1), A_MEMBER, null, null).path("aliases").toString()).doesNotContain("Sea Hawk II");
        assertThat(data(get("/graph/relations/" + pr), A_MEMBER, null, null).path("source_entity_id").asText()).isEqualTo(p2);
        // 已拆分不能再拆
        call(post("/graph/entities/" + p1 + "/split"), BIZ, "PUBLIC", Map.of("merged_id", p2,
                "expected_version", split.path("version").asInt(), "reason", "again"), 409);
        assertThat(data(get("/graph/entities/" + p1 + "/merges"), BIZ, "PUBLIC", null)).isEmpty();
    }

    @Test
    void assessmentsAreRemindedBeforeAndExpireAfterValidUntil() throws Exception {
        JsonNode g = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(entity("x", "organization", "Expiry Org", Map.of(), Map.of())), List.of(), List.of()));
        String ent = g.path("entities").get(0).path("id").asText();
        Instant now = Instant.now();
        String soon = data(post("/assessments"), BIZ, "ORG-A", Map.of("title", "Soon", "statement", "s", "reason", "r",
                "author_id", "A-M1", "valid_until", now.plus(Duration.ofDays(3)).toString(),
                "basis", List.of(Map.of("type", "entity", "id", ent)))).path("id").asText();
        String later = data(post("/assessments"), BIZ, "ORG-A", Map.of("title", "Later", "statement", "s", "reason", "r",
                "author_id", "A-M1", "valid_until", now.plus(Duration.ofDays(30)).toString(),
                "basis", List.of(Map.of("type", "entity", "id", ent)))).path("id").asText();

        // 到期前 7 天内提醒一次，重复执行不再提醒
        CLOCK.set(now);
        assessmentService.sweepExpiry(Duration.ofDays(7));
        assessmentService.sweepExpiry(Duration.ofDays(7));
        List<JsonNode> reminders = events("data.assessment.expiring").stream()
                .filter(e -> List.of(soon, later).contains(e.path("data").path("assessment_id").asText())).toList();
        assertThat(reminders).hasSize(1);
        assertThat(reminders.get(0).path("data").path("assessment_id").asText()).isEqualTo(soon);
        assertThat(reminders.get(0).path("data").path("author_id").asText()).isEqualTo("A-M1");
        assertThat(reminders.get(0).path("org_id").asText()).isEqualTo("ORG-A");

        // 到期后标记为过期，记录版本；未到期的不变
        CLOCK.set(now.plus(Duration.ofDays(4)));
        assessmentService.sweepExpiry(Duration.ofDays(7));
        CLOCK.set(null); // 令牌按当前时间校验
        JsonNode a = data(get("/assessments/" + soon), A_MEMBER, null, null);
        assertThat(a.path("state").asText()).isEqualTo("expired");
        assertThat(a.path("version").asInt()).isEqualTo(2);
        assertThat(data(get("/assessments/" + later), A_MEMBER, null, null).path("state").asText()).isEqualTo("pending_confirmation");
        List<JsonNode> expired = events("data.assessment.expired").stream()
                .filter(e -> e.path("data").path("assessment_id").asText().equals(soon)).toList();
        assertThat(expired).hasSize(1);
        assertThat(expired.get(0).path("data").path("previous_state").asText()).isEqualTo("pending_confirmation");
        assertThat(admin.queryForObject("SELECT count(*) FROM da_object_version WHERE object_id = ?", Integer.class, soon)).isEqualTo(2);
        CLOCK.set(null);
    }

    @Test
    void evidenceChangesShakeAssessmentBasisAndOrphanRelationsAreRevoked() throws Exception {
        // 评审 Z33、Z34：追加、作废证据不改对象版本，但会改依据指纹；重新处理作废的证据发出图谱变化；证据归零的候选关系宽限期后撤销
        String asset = storedAsset("ORG-A", "Basis intercept", "body");
        data(put("/assets/" + asset + "/machine-results/BF1"), MODEL, "ORG-A", machineResult("whisper-v1", "Captain Li"));
        String segment = admin.queryForObject("SELECT id FROM da_segment WHERE task_id = 'BF1'", String.class);
        JsonNode g = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(entity("a", "organization", "Basis Alpha", Map.of(), Map.of()), entity("b", "organization", "Basis Beta", Map.of(), Map.of())),
                List.of(relation("ab", "a", "communicates_with", "b")),
                List.of(Map.of("relation", Map.of("ref", "ab"), "asset_id", asset, "segment_id", segment, "source_family", "sigint"),
                        Map.of("entity", Map.of("ref", "a"), "asset_id", asset, "source_family", "sigint", "kind", "manual"))));
        String alpha = g.path("entities").get(0).path("id").asText();
        String rel = g.path("relations").get(0).path("id").asText();
        String asm = data(post("/assessments"), BIZ, "ORG-A", Map.of("title", "Basis", "statement", "s", "reason", "r", "author_id", "A-M1",
                "basis", List.of(Map.of("type", "entity", "id", alpha), Map.of("type", "relation", "id", rel)))).path("id").asText();
        JsonNode basis = data(get("/assessments/" + asm), A_MEMBER, null, null);
        assertThat(basis.path("basis").get(1).path("assets").toString()).contains(asset);
        assertThat(basis.path("basis").get(1).path("fp").asText()).hasSize(64);
        assertThat(basis.path("basis_changed")).isEmpty();

        // 追加证据（另一份素材）：实体版本不变，依据列为“有更新”
        String asset2 = storedAsset("ORG-A", "Basis report", "body");
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(), List.of(Map.of("entity", Map.of("id", alpha),
                "asset_id", asset2, "source_family", "osint"))));
        JsonNode upd = data(get("/assessments/" + asm), A_MEMBER, null, null).path("basis_changed");
        assertThat(upd).hasSize(1);
        assertThat(upd.get(0).path("kind").asText()).isEqualTo("updated");
        assertThat(upd.get(0).path("new_assets").toString()).contains(asset2);

        // 重新处理：旧结果的机器证据作废，发出图谱变化（业务服务据此重新印证）；关系的证据归零，依据“动摇”
        int before = events("data.graph.changed").size();
        data(put("/assets/" + asset + "/machine-results/BF2"), MODEL, "ORG-A", machineResult("whisper-v2", "Captain Li"));
        List<JsonNode> gc = events("data.graph.changed");
        assertThat(gc.size()).isGreaterThan(before);
        assertThat(gc.get(gc.size() - 1).toString()).contains(rel).contains("重新处理");
        JsonNode shaken = data(get("/assessments/" + asm), A_MEMBER, null, null);
        assertThat(shaken.path("basis_shaken").asBoolean()).isTrue();

        // 宽限期内：不撤销、不通知
        Duration grace = Duration.ofHours(1);
        assertThat(assessmentService.sweepOrphans(grace)).isZero();
        assertThat(assessmentService.sweepBasis(grace)).isZero();
        assertThat(data(get("/graph/relations/" + rel), A_MEMBER, null, null).path("state").asText()).isEqualTo("system_discovered");
        // 宽限期过后：证据归零的候选关系撤销；依据巡检只就“版本没变、指纹变了”的对象通知一次
        assertThat(assessmentService.sweepOrphans(Duration.ZERO)).isEqualTo(1);
        assertThat(data(get("/graph/relations/" + rel), A_MEMBER, null, null).path("state").asText()).isEqualTo("revoked");
        assertThat(assessmentService.sweepBasis(Duration.ZERO)).isEqualTo(1);
        assertThat(assessmentService.sweepBasis(Duration.ZERO)).isZero();
        List<JsonNode> bc = events("data.assessment.basis-changed").stream()
                .filter(e -> e.path("data").path("assessment_id").asText().equals(asm)).toList();
        assertThat(bc).isNotEmpty();
        JsonNode last = bc.get(bc.size() - 1).path("data");
        assertThat(last.path("changed_objects").toString()).contains(alpha).contains(asset2);
        assertThat(last.path("author_id").asText()).isEqualTo("A-M1");

        // 复核依据：快照更新为当前状态，原因记入版本；之后不再列出变化
        call(post("/assessments/" + asm + "/rebaseline"), BIZ, "ORG-A", Map.of(), 400);
        JsonNode rb = data(post("/assessments/" + asm + "/rebaseline"), BIZ, "ORG-A", Map.of("reason", "维持：已复核（A-M1）"));
        assertThat(rb.path("reviewed_changes")).hasSize(2);
        assertThat(data(get("/assessments/" + asm), A_MEMBER, null, null).path("basis_changed")).isEmpty();
        assertThat(admin.queryForObject("SELECT reason FROM da_object_version WHERE object_id = ? ORDER BY version DESC LIMIT 1",
                String.class, asm)).startsWith("复核依据：");
    }

    /** 手法标签（设计 3.2）：断言带的编码保存下来，来自断言的证据沿用；不合格式的丢弃，分析员可以在证据上直接给。 */
    @Test
    void methodTagsFlowFromAssertionsToEvidence() throws Exception {
        String asset = storedAsset("ORG-A", "Transponder report", "body");
        Map<String, Object> mr = new LinkedHashMap<>(machineResult("whisper-v1", "Captain Li"));
        mr.put("assertions", List.of(Map.of("subject_ref", "m1", "object_ref", "m2", "relation_type", "aboard", "segment_seq", 0,
                "snippet", "Captain Li is aboard the ship", "method_tags", List.of("transponder_off", "Bad Tag!", "transponder_off", "loiter"))));
        data(put("/assets/" + asset + "/machine-results/MT1"), MODEL, "ORG-A", mr);
        String assertion = admin.queryForObject("SELECT id FROM da_assertion WHERE task_id = 'MT1'", String.class);
        assertThat(admin.queryForObject("SELECT array_to_string(method_tags, ',') FROM da_assertion WHERE id = ?", String.class, assertion))
                .isEqualTo("transponder_off,loiter");
        String segment = admin.queryForObject("SELECT id FROM da_segment WHERE task_id = 'MT1'", String.class);
        JsonNode g = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(entity("a", "organization", "Mt Alpha", Map.of(), Map.of()), entity("b", "organization", "Mt Beta", Map.of(), Map.of())),
                List.of(relation("ab", "a", "communicates_with", "b")),
                List.of(Map.of("relation", Map.of("ref", "ab"), "asset_id", asset, "segment_id", segment, "assertion_id", assertion,
                                "source_family", "sigint", "snippet", "Captain Li is aboard the ship"),
                        Map.of("relation", Map.of("ref", "ab"), "asset_id", asset, "source_family", "osint", "kind", "manual",
                                "method_tags", List.of("ais_dark")))));
        String rel = g.path("relations").get(0).path("id").asText();
        JsonNode ev = data(post("/graph/evidence:query"), A_MEMBER, null, Map.of("relation_ids", List.of(rel), "per_object", 5))
                .path("relations").path(rel);
        List<String> tags = new ArrayList<>();
        ev.path("items").forEach(e -> e.path("method_tags").forEach(t -> tags.add(t.asText())));
        assertThat(tags).containsExactlyInAnyOrder("transponder_off", "loiter", "ais_dark");
        // 关系出处带两端实体（印证引擎找相关航迹用）
        JsonNode ends = data(get("/lineage/relation/" + rel), A_MEMBER, null, null).path("endpoints");
        assertThat(ends).hasSize(2);
        List<String> labels = new ArrayList<>();
        ends.forEach(e -> labels.add(e.path("label").asText()));
        assertThat(labels).containsExactlyInAnyOrder("Mt Alpha", "Mt Beta");
    }

    /** 可能同一目标（doc/实体手工合并设计.md 第 10 节）：相同属性（格式不同也能对上）、共同相邻实体；排除否决、类型不兼容、高连接度。 */
    @Test
    void similarEntitiesShareAttributesOrNeighbors() throws Exception {
        JsonNode g = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(
                entity("p1", "person", "Sim Ali Hamdan", Map.of(), Map.of("phone", "+971 50-123 4567")),
                entity("p2", "person", "Sim A. Hamdan", Map.of(), Map.of("phone", "971501234567")),
                entity("p3", "person", "Sim Denied", Map.of(), Map.of("phone", "(971) 501234567")),
                entity("p4", "person", "Sim Courier", Map.of(), Map.of()),
                entity("o9", "organization", "Sim Front Co", Map.of(), Map.of()),
                entity("n1", "organization", "Sim N1", Map.of(), Map.of()),
                entity("n2", "organization", "Sim N2", Map.of(), Map.of()),
                entity("n3", "organization", "Sim N3", Map.of(), Map.of())),
                List.of(relation("r11", "p1", "communicates_with", "n1"), relation("r12", "p1", "communicates_with", "n2"),
                        relation("r13", "p1", "communicates_with", "n3"), relation("r41", "p4", "communicates_with", "n1"),
                        relation("r42", "p4", "communicates_with", "n2"), relation("r43", "p4", "communicates_with", "n3"),
                        relation("r91", "o9", "communicates_with", "n1"), relation("r92", "o9", "communicates_with", "n2"),
                        relation("r93", "o9", "communicates_with", "n3")),
                List.of()));
        Map<String, String> ids = new LinkedHashMap<>();
        for (JsonNode e : g.path("entities")) {
            ids.put(data(get("/graph/entities/" + e.path("id").asText()), A_MEMBER, null, null).path("label").asText(), e.path("id").asText());
        }
        admin.update("UPDATE gr_entity SET state = 'denied' WHERE id = ?", ids.get("Sim Denied"));
        String p1 = ids.get("Sim Ali Hamdan");
        JsonNode sim = data(post("/graph/entities/" + p1 + "/similar"), BIZ, "ORG-A", Map.of("properties", List.of("phone", "date_of_birth")));
        JsonNode byPhone = find(sim, "entity_id", ids.get("Sim A. Hamdan"));
        assertThat(byPhone.path("shared_properties").path("phone").asText()).isEqualTo("971501234567");
        JsonNode byNb = find(sim, "entity_id", ids.get("Sim Courier"));
        assertThat(byNb.path("shared_neighbor_count").asInt()).isEqualTo(3);
        assertThat(byNb.path("neighbor_count").asInt()).isEqualTo(3);
        assertThat(byNb.path("candidate_neighbor_count").asInt()).isEqualTo(3);
        assertThat(byNb.path("directly_related").asBoolean()).isFalse();
        assertThat(sim.toString()).doesNotContain(ids.get("Sim Denied")).doesNotContain(ids.get("Sim Front Co"));
        // 相邻实体连接度超过上限：不计入
        JsonNode hub = data(post("/graph/entities/" + p1 + "/similar"), BIZ, "ORG-A", Map.of("max_neighbor_degree", 2));
        assertThat(hub.toString()).doesNotContain(ids.get("Sim Courier"));
        call(post("/graph/entities/" + p1 + "/similar"), BIZ, "ORG-A", Map.of("min_shared_neighbors", 0), 400);
        // 只读：业务服务的异步任务调用时不带 Idempotency-Key（2026-12-29 线上因此全部 400）
        MvcResult noKey = mvc.perform(post("/graph/entities/" + p1 + "/similar").header("Authorization", "Bearer " + BIZ)
                .header("X-Basira-Org-Id", "ORG-A").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(Map.of("properties", List.of("phone"))))).andReturn();
        assertThat(noKey.getResponse().getStatus()).as(noKey.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
    }

    /** 提及的别名（doc/实体手工合并设计.md 第 9 节）：写入并读回，去重；格式不对拒绝。 */
    @Test
    void mentionAliasesAreStored() throws Exception {
        String asset = storedAsset("ORG-A", "Alias report", "body");
        Map<String, Object> mr = new LinkedHashMap<>(machineResult("whisper-v1", "Abu Khalil"));
        mr.put("mentions", List.of(Map.of("ref", "m1", "segment_seq", 0, "text", "Abu Khalil", "entity_type", "person",
                "aliases", List.of("Khalil Nasser", " Khalil Nasser ", "the Engineer"))));
        mr.put("assertions", List.of());
        data(put("/assets/" + asset + "/machine-results/AL1"), MODEL, "ORG-A", mr);
        JsonNode m = find(data(get("/assets/" + asset + "/mentions"), A_MEMBER, null, null), "text", "Abu Khalil");
        List<String> aliases = new ArrayList<>();
        m.path("aliases").forEach(x -> aliases.add(x.asText()));
        assertThat(aliases).containsExactly("Khalil Nasser", "the Engineer");
        mr.put("mentions", List.of(Map.of("ref", "m1", "segment_seq", 0, "text", "Abu Khalil", "entity_type", "person",
                "aliases", List.of("a", "b", "c", "d"))));
        call(put("/assets/" + asset + "/machine-results/AL2"), MODEL, "ORG-A", mr, 400);
    }

    @Test
    void subgraphPathsTimelineAndLineage() throws Exception {
        String asset = storedAsset("ORG-A", "Intercept", "body");
        data(put("/assets/" + asset + "/machine-results/TL1"), MODEL, "ORG-A", machineResult("whisper-v1", "Captain Li"));
        String assertion = admin.queryForObject("SELECT id FROM da_assertion WHERE task_id = 'TL1'", String.class);
        String segment = admin.queryForObject("SELECT id FROM da_segment WHERE task_id = 'TL1'", String.class);
        // 评审 Z38：片段逐字出自原文时标为已核对并记录位置；改写过的片段标为未核对、不记位置（不采信调用方给的位置）
        assertThat(admin.queryForMap("SELECT snippet_verified, snippet_start, snippet_end FROM da_assertion WHERE id = ?", assertion))
                .containsEntry("snippet_verified", true).containsEntry("snippet_start", 0).containsEntry("snippet_end", 32);
        Map<String, Object> para = new LinkedHashMap<>(machineResult("whisper-v1", "Captain Li"));
        para.put("assertions", List.of(Map.of("subject_ref", "m1", "object_ref", "m2", "relation_type", "aboard", "segment_seq", 0,
                "snippet", "Captain Li is aboard the ship", "snippet_start", 0, "snippet_end", 10)));
        data(put("/assets/" + storedAsset("ORG-A", "Para", "body") + "/machine-results/TL1P"), MODEL, "ORG-A", para);
        assertThat(admin.queryForMap("SELECT snippet_verified, snippet_start FROM da_assertion WHERE task_id = 'TL1P'"))
                .containsEntry("snippet_verified", false).containsEntry("snippet_start", null);
        JsonNode g = data(post("/graph/changes"), BIZ, "ORG-A", changes(
                List.of(entity("a", "organization", "Alpha", Map.of(), Map.of()), entity("b", "organization", "Beta", Map.of(), Map.of()),
                        entity("c", "organization", "Gamma", Map.of(), Map.of()), entity("d", "organization", "Delta", Map.of(), Map.of())),
                List.of(relation("ab", "a", "communicates_with", "b"), relation("bc", "b", "communicates_with", "c"),
                        relation("cd", "c", "communicates_with", "d")),
                List.of(Map.of("relation", Map.of("ref", "ab"), "asset_id", asset, "segment_id", segment, "assertion_id", assertion,
                        "source_family", "sigint", "snippet", "Alpha called Beta"))));
        List<String> ids = new ArrayList<>();
        g.path("entities").forEach(n -> ids.add(n.path("id").asText()));
        String ab = g.path("relations").get(0).path("id").asText();
        // 对称关系只存一条，端点按 ID 排序
        JsonNode abRel = data(get("/graph/relations/" + ab), A_MEMBER, null, null);
        assertThat(abRel.path("source_entity_id").asText().compareTo(abRel.path("target_entity_id").asText())).isNegative();

        JsonNode sub = data(post("/graph/subgraph"), A_MEMBER, null, Map.of("seed_ids", List.of(ids.get(0)), "depth", 2));
        assertThat(sub.path("nodes")).hasSize(3);
        assertThat(sub.path("edges")).hasSize(2);
        JsonNode capped = data(post("/graph/subgraph"), A_MEMBER, null, Map.of("seed_ids", List.of(ids.get(0)), "depth", 3, "max_nodes", 2));
        assertThat(capped.path("truncated").asBoolean()).isTrue();
        assertThat(capped.path("nodes")).hasSize(2);
        call(post("/graph/subgraph"), A_MEMBER, null, Map.of("seed_ids", List.of(ids.get(0)), "depth", 4), 400);
        // B 从 A 的实体出发什么也看不到
        assertThat(data(post("/graph/subgraph"), B_MEMBER, null, Map.of("seed_ids", List.of(ids.get(0)), "depth", 2)).path("nodes")).isEmpty();

        JsonNode paths = data(post("/graph/paths"), A_MEMBER, null, Map.of("from_id", ids.get(0), "to_id", ids.get(3)));
        assertThat(paths.path("paths")).hasSize(1);
        assertThat(paths.path("paths").get(0).path("node_ids")).hasSize(4);
        assertThat(paths.path("paths").get(0).path("node_ids").get(3).asText()).isEqualTo(ids.get(3));

        JsonNode timeline = data(get("/graph/timeline").param("entity_id", ids.get(1)), A_MEMBER, null, null);
        assertThat(timeline).hasSize(1);
        // 素材得到的图谱对象（本文档关系图谱）：只有带这条素材证据的关系及其两端
        JsonNode ag = data(get("/assets/" + asset + "/graph"), A_MEMBER, null, null);
        assertThat(ag.path("relations")).hasSize(1);
        assertThat(ag.path("relations").get(0).path("id").asText()).isEqualTo(ab);
        assertThat(ag.path("relations").get(0).path("snippet").asText()).isEqualTo("Alpha called Beta");
        // 证据片段与断言不一致：不沿用断言的核对结果
        assertThat(ag.path("relations").get(0).path("snippet_verified").asBoolean(true)).isFalse();
        assertThat(ag.path("relations").get(0).path("segment_id").asText()).isEqualTo(segment);
        assertThat(ag.path("entities").findValuesAsText("label")).containsExactlyInAnyOrder("Alpha", "Beta");
        assertThat(data(get("/assets/" + asset + "/graph"), B_MEMBER, null, null).path("relations")).isEmpty();
        JsonNode lineage = data(get("/lineage/relation/" + ab), A_MEMBER, null, null);
        JsonNode ev = lineage.path("evidence").get(0);
        assertThat(ev.path("assertion").path("model_version").asText()).isEqualTo("whisper-v1");
        assertThat(ev.path("segment").path("text").asText()).contains("Captain Li");
        assertThat(ev.path("asset").path("title").asText()).isEqualTo("Intercept");

        // 证据引用的任务结果不能被同一任务号覆盖
        call(put("/assets/" + asset + "/machine-results/TL1"), MODEL, "ORG-A", machineResult("whisper-v1", "X"), 409);

        // 检索：子串匹配标题和转写段（中文也可用）
        String zh = storedAsset("ORG-A", "港口观察报告", "body");
        JsonNode s = data(post("/search"), A_MEMBER, null, Map.of("q", "港口观察"));
        assertThat(s.path("items").toString()).contains(zh);
        JsonNode s2 = data(post("/search"), A_MEMBER, null, Map.of("q", "Captain Li"));
        assertThat(s2.path("items").get(0).path("snippet").asText()).contains("Captain Li");
        // 任一语言的译文都能检索到；摘要始终是原文
        JsonNode s3 = data(post("/search"), A_MEMBER, null, Map.of("q", "يبلغ من السفينة"));
        assertThat(s3.path("items").get(0).path("snippet").asText()).contains("reports from the ship");
        // 与标题相同的那一段的译文作为标题译文
        String titled = storedAsset("ORG-A", "Fleet leaves port", "body");
        data(put("/assets/" + titled + "/machine-results/TT1"), MODEL, "ORG-A", Map.of("model_name", "pipeline", "model_version", "v1",
                "segments", List.of(Map.of("seq", 0, "text", "Fleet leaves port", "language", "en",
                        "translations", Map.of("zh", "舰队离港", "ar", "الأسطول يغادر الميناء")),
                        Map.of("seq", 1, "text", "Chart: tonnage by port", "origin", "ocr_image", "translations", Map.of("zh", "图表：各港吨位")),
                        Map.of("seq", 2, "text", "y", "origin", "bogus")),
                "mentions", List.of(), "assertions", List.of(), "embeddings", List.of()));
        // 段落的文字来源：图片中识别出的文字单独标出；没有或不认识的按正文
        JsonNode segs = data(get("/assets/" + titled + "/segments"), A_MEMBER, null, null);
        assertThat(segs.findValuesAsText("origin")).containsExactly("text", "ocr_image", "text");
        JsonNode s4 = data(post("/search"), A_MEMBER, null, Map.of("q", "Fleet leaves"));
        assertThat(s4.path("items").get(0).path("title_translations").path("ar").asText()).isEqualTo("الأسطول يغادر الميناء");
        // 新闻列表：全文译文不含配图文字，配图文字及其译文单独给出
        JsonNode listed = data(get("/assets").param("source_type", "news").param("q", titled), A_MEMBER, null, null).path("items").get(0);
        assertThat(listed.path("translations").path("zh").asText()).isEqualTo("舰队离港");
        assertThat(listed.path("picture_text").asText()).isEqualTo("Chart: tonnage by port");
        assertThat(listed.path("picture_translations").path("zh").asText()).isEqualTo("图表：各港吨位");
        call(put("/assets/" + titled + "/machine-results/TT2"), MODEL, "ORG-A", Map.of("model_name", "pipeline", "model_version", "v1",
                "segments", List.of(Map.of("seq", 0, "text", "x", "translations", Map.of("Not A Lang", "x"))),
                "mentions", List.of(), "assertions", List.of(), "embeddings", List.of()), 400);
        assertThat(data(post("/search"), B_MEMBER, null, Map.of("q", "港口观察")).path("items")).isEmpty();
    }

    @Test
    void ontologyIsCachedAndUpdatedOnPublish() throws Exception {
        ontologyStore.reset();
        STUB.bizDown = true;
        // 业务服务不可用：用库中缓存的版本
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("o", "organization", "Cached", Map.of(), Map.of())), List.of(), List.of()));
        STUB.bizDown = false;
        Map<String, Object> v2 = ontology(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> types = (List<Map<String, Object>>) v2.get("entity_types");
        types.add(Map.of("code", "drone", "parent", "aircraft", "properties", List.of()));
        STUB.ontology = v2;
        intake.handle(Map.of("event_id", "EVT-O2", "org_id", "PLATFORM"), event("EVT-O2", "biz.ontology.published", "basira-biz", "PLATFORM",
                Map.of("version", 2)));
        JsonNode d = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("d", "drone", "UAV-1", Map.of(), Map.of())), List.of(), List.of()));
        assertThat(data(get("/graph/entities/" + d.path("entities").get(0).path("id").asText()), A_MEMBER, null, null)
                .path("ontology_version").asInt()).isEqualTo(2);
        // 查询按类型层级展开：查 aircraft 能找到 drone
        JsonNode r = data(get("/graph/resolve").param("names", "UAV-1").param("type", "aircraft"), A_MEMBER, null, null);
        assertThat(r).hasSize(1);
    }

    /** 离线地名库：唯一、可信的候选自动采用；有歧义或只按别名命中小地方的留给人选（设计 3.1）。 */
    @Test
    void gazetteerFillsLocationCoordinatesOnlyWhenUnambiguous() throws Exception {
        gazetteer.load();
        assertThat(data(get("/gazetteer/info"), A_MEMBER, null, null).path("rows").asInt()).isGreaterThan(20000);
        JsonNode ents = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(
                entity("a", "location", "Bandar Abbas", Map.of(), Map.of()), entity("b", "location", "Tehran", Map.of(), Map.of()),
                entity("c", "facility", "OMDB", Map.of(), Map.of()), entity("d", "location", "Red Sea", Map.of(), Map.of()),
                entity("e", "location", "Kyiv", Map.of(), Map.of()), entity("f", "location", "Kabul", Map.of(), Map.of()),
                entity("g", "location", "Kaliningrad", Map.of(), Map.of()), entity("h", "location", "California", Map.of(), Map.of()),
                entity("i", "location", "Abu Dhabi", Map.of(), Map.of()), entity("j", "location", "Philadelphia", Map.of(), Map.of())),
                List.of(), List.of())).path("entities");
        String[] id = new String[10];
        for (int i = 0; i < 10; i++) {
            id[i] = ents.get(i).path("id").asText();
        }
        int[] n = geoAutoFill.run(500);
        assertThat(n[1]).isGreaterThanOrEqualTo(3);
        JsonNode abbas = data(get("/graph/entities/" + id[0]), A_MEMBER, null, null).path("geo");
        assertThat(abbas.path("source").asText()).isEqualTo("gazetteer");
        assertThat(abbas.path("ref").asText()).isEqualTo("g141681");
        assertThat(abbas.path("lat").asDouble()).isBetween(27.1, 27.3);
        // 德黑兰不在关注区域，别名命中的是小城：不自动采用
        assertThat(data(get("/graph/entities/" + id[1]), A_MEMBER, null, null).path("geo").isNull()).isTrue();
        // 设施按代码命中机场
        assertThat(data(get("/graph/entities/" + id[2]), A_MEMBER, null, null).path("geo").path("ref").asText()).isEqualTo("g6300096");
        // 城市和同名的州：取城市
        assertThat(data(get("/graph/entities/" + id[4]), A_MEMBER, null, null).path("geo").path("ref").asText()).isEqualTo("g703448");
        // 与区域外大城市、国家同名的（Kabul、Kaliningrad 的旧称 Korolev、Philadelphia 的古称 Amman）、迪拜的人工岛：不自动采用
        for (int i : new int[] {5, 6, 7, 9}) {
            assertThat(data(get("/graph/entities/" + id[i]), A_MEMBER, null, null).path("geo").isNull()).as("entity %d", i).isTrue();
        }
        // 阿布扎比：城市，不是同名的岛
        assertThat(data(get("/graph/entities/" + id[8]), A_MEMBER, null, null).path("geo").path("ref").asText()).isEqualTo("g292968");
        // 红海有多个相距很远的候选：列给人选
        JsonNode cand = data(get("/graph/entities/" + id[3] + "/geo-candidates"), A_MEMBER, null, null);
        assertThat(cand.path("candidates").size()).isGreaterThanOrEqualTo(2);
        assertThat(cand.path("auto").isNull()).isTrue();
        JsonNode red = data(get("/graph/entities/" + id[3]), A_MEMBER, null, null);
        Map<String, Object> pick = new LinkedHashMap<>();
        pick.put("id", id[3]);
        pick.put("expected_version", red.path("version").asInt());
        pick.put("geo", Map.of("lat", 0, "lng", 0, "source", "gazetteer", "ref", "g350155"));
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(pick), List.of(), List.of()));
        JsonNode picked = data(get("/graph/entities/" + id[3]), A_MEMBER, null, null).path("geo");
        assertThat(picked.path("lat").asDouble()).isNotZero();
        assertThat(picked.path("precision_km").asDouble()).isEqualTo(100.0);
        // 人工填写；改其他字段时坐标来源保留
        Map<String, Object> manual = new LinkedHashMap<>();
        manual.put("id", id[1]);
        manual.put("expected_version", data(get("/graph/entities/" + id[1]), A_MEMBER, null, null).path("version").asInt());
        manual.put("geo", Map.of("lat", 35.69, "lng", 51.39));
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(manual), List.of(), List.of()));
        JsonNode tehran = data(get("/graph/entities/" + id[1]), A_MEMBER, null, null);
        assertThat(tehran.path("geo").path("source").asText()).isEqualTo("manual");
        // 坐标变了：图谱变化事件中该实体带 corroboration_inputs（业务服务据此重新印证它的关系）
        List<JsonNode> geoEvents = events("data.graph.changed");
        assertThat(geoEvents.get(geoEvents.size() - 1).toString()).contains(id[1]).contains("\"corroboration_inputs\":true");
        Map<String, Object> rename = new LinkedHashMap<>();
        rename.put("id", id[1]);
        rename.put("expected_version", tehran.path("version").asInt());
        rename.put("aliases", List.of("Teheran"));
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(rename), List.of(), List.of()));
        assertThat(data(get("/graph/entities/" + id[1]), A_MEMBER, null, null).path("geo").path("source").asText()).isEqualTo("manual");
        List<JsonNode> renameEvents = events("data.graph.changed");
        assertThat(renameEvents.get(renameEvents.size() - 1).toString()).contains(id[1]).doesNotContain("corroboration_inputs");
        // 不存在的地名库记录、来源不合法
        Map<String, Object> bad = new LinkedHashMap<>(pick);
        bad.put("expected_version", data(get("/graph/entities/" + id[3]), A_MEMBER, null, null).path("version").asInt());
        bad.put("geo", Map.of("lat", 1, "lng", 1, "source", "gazetteer", "ref", "g0"));
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(bad), List.of(), List.of()), 400);
        bad.put("geo", Map.of("lat", 1, "lng", 1, "source", "guess"));
        call(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(bad), List.of(), List.of()), 400);
        // 查地名库：代码、名称
        assertThat(data(get("/gazetteer/search").param("q", "omdb"), A_MEMBER, null, null).get(0).path("id").asText()).isEqualTo("g6300096");
        assertThat(data(get("/gazetteer/search").param("q", "Strait of Hormuz"), A_MEMBER, null, null).get(0).path("feature").asText())
                .isEqualTo("H.STRT");
        // 原文坐标（抽取的坐标属性）优先于地名库，但不覆盖人工填写的
        String asset = storedAsset("ORG-A", "Coordinates report", "body");
        Map<String, Object> coord = Map.of("lat", 50.4501, "lng", 30.5234, "precision_km", 0.1, "text", "50.4501N 30.5234E");
        Map<String, Object> pv = changes(List.of(), List.of(), List.of());
        pv.put("property_values", List.of(
                Map.of("entity", Map.of("id", id[4]), "property", "coordinates", "value", coord, "kind", "extracted", "asset_id", asset),
                Map.of("entity", Map.of("id", id[1]), "property", "coordinates", "value", coord, "kind", "extracted", "asset_id", asset)));
        data(post("/graph/changes"), BIZ, "ORG-A", pv);
        JsonNode kyiv = data(get("/graph/entities/" + id[4]), A_MEMBER, null, null).path("geo");
        assertThat(kyiv.path("source").asText()).isEqualTo("text");
        assertThat(kyiv.path("lat").asDouble()).isEqualTo(50.4501);
        assertThat(kyiv.path("precision_km").asDouble()).isEqualTo(0.1);
        assertThat(data(get("/graph/entities/" + id[1]), A_MEMBER, null, null).path("geo").path("lat").asDouble()).isEqualTo(35.69);
        // 同一版地名库不重复检查
        assertThat(geoAutoFill.run(500)[0]).isZero();
        // 复核以前自动采用的：规则改了以后不再成立的清除（记版本），仍成立的保留；人工选择的不复核
        admin.update("UPDATE gr_entity SET lat = 25.2, lng = 55.14, geo_source = 'gazetteer', geo_ref = 'g11886909', geo_checked = 'auto:old' "
                + "WHERE id = ?", id[7]);
        admin.update("UPDATE gr_entity SET geo_checked = 'auto:old' WHERE id = ?", id[0]);
        int californiaVersion = data(get("/graph/entities/" + id[7]), A_MEMBER, null, null).path("version").asInt();
        int[] again = geoAutoFill.run(500);
        assertThat(again[2]).isEqualTo(1);
        JsonNode california = data(get("/graph/entities/" + id[7]), A_MEMBER, null, null);
        assertThat(california.path("geo").isNull()).isTrue();
        assertThat(california.path("version").asInt()).isEqualTo(californiaVersion + 1);
        assertThat(data(get("/graph/entities/" + id[0]), A_MEMBER, null, null).path("geo").path("ref").asText()).isEqualTo("g141681");
        assertThat(admin.queryForObject("SELECT geo_checked FROM gr_entity WHERE id = ?", String.class, id[0])).startsWith("auto:")
                .isNotEqualTo("auto:old");
        assertThat(admin.queryForObject("SELECT geo_checked FROM gr_entity WHERE id = ?", String.class, id[3])).isNull();
    }

    /** 公共组织融合公共素材时写抽取属性值（曾因 Set.of(PUBLIC, PUBLIC) 抛错，整次融合失败）。 */
    @Test
    void publicFusionWritesExtractedPropertyValuesForPublicAssets() throws Exception {
        String asset = storedAsset("PUBLIC", "Public flag report", "body");
        Map<String, Object> ch = changes(List.of(entity("v", "vessel", "Pub Pv Ship", Map.of(), Map.of())), List.of(), List.of());
        ch.put("property_values", List.of(Map.of("entity", Map.of("ref", "v"), "property", "flag", "value", "IR",
                "kind", "extracted", "asset_id", asset)));
        JsonNode r = data(post("/graph/changes"), BIZ, "PUBLIC", ch);
        assertThat(r.path("property_value_ids")).hasSize(1);
        String ship = r.path("entities").get(0).path("id").asText();
        assertThat(data(get("/graph/entities/" + ship), BIZ, "PUBLIC", null).path("properties").path("flag").asText()).isEqualTo("IR");
    }

    /** 审批期间只是印证强度变化时照常提升；描述等语义字段变化时仍是版本冲突，并列出改了哪些字段（评审 Z26）。 */
    @Test
    void promoteToleratesStrengthDriftButNotSemanticChanges() throws Exception {
        JsonNode g = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(
                entity("a", "person", "Drift Person A", Map.of(), Map.of()), entity("b", "organization", "Drift Org B", Map.of(), Map.of()),
                entity("c", "organization", "Drift Org C", Map.of(), Map.of())),
                List.of(relation("r", "a", "communicates_with", "b"), relation("r2", "a", "communicates_with", "c")), List.of()));
        String rel = g.path("relations").get(0).path("id").asText();
        String rel2 = g.path("relations").get(1).path("id").asText();
        // 提交审批时是版本 1；审批期间印证强度写回两次 → 版本 3
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", rel, "expected_version", 1, "corroboration_strength", "weak")), List.of()));
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", rel, "expected_version", 2, "corroboration_strength", "strong")), List.of()));
        JsonNode ok = data(post("/graph/promote"), BIZ, "ORG-A", Map.of("approval_id", "APR-DRIFT1", "reason", "approved",
                "relations", List.of(Map.of("id", rel, "expected_version", 1))));
        assertThat(ok.path("promoted").toString()).contains(rel);
        assertThat(data(get("/graph/relations/" + rel), A_MEMBER, null, null).path("tier").asText()).isEqualTo("TRUSTED");
        // 描述被改过：不提升，详情列出 description
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", rel2, "expected_version", 1, "description", "改过的描述")), List.of()));
        JsonNode err = call(post("/graph/promote"), BIZ, "ORG-A", Map.of("approval_id", "APR-DRIFT2", "reason", "approved",
                "relations", List.of(Map.of("id", rel2, "expected_version", 1))), 409);
        assertThat(err.toString()).contains("DATA-CONFLICT-0001", "description");
        assertThat(data(get("/graph/relations/" + rel2), A_MEMBER, null, null).path("tier").asText()).isEqualTo("CANDIDATE");
    }

    /** 实体列表：模糊匹配（忽略大小写、标点和空格），按组织、类型过滤，名称开头相同的排在前面，分页。 */
    @Test
    void entityListMatchesLooselyAndFiltersByOrg() throws Exception {
        data(post("/graph/changes"), BIZ, "PUBLIC", changes(List.of(
                entity("a", "vessel", "USS Hershel \"Woody\" Williams Listtest", Map.of(), Map.of()),
                entity("b", "aircraft", "HC-130J Listtest", Map.of(), Map.of()),
                entity("c", "vessel", "Williams Listtest Tug", Map.of(), Map.of())), List.of(), List.of()));
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("d", "vessel", "Williams Org Listtest", Map.of(), Map.of())),
                List.of(), List.of()));
        JsonNode r = data(get("/graph/entities").param("q", "woody WILLIAMS").param("org", "PUBLIC"), BIZ, "PUBLIC", null);
        assertThat(r.path("items").toString()).contains("Hershel").doesNotContain("Org Listtest");
        assertThat(data(get("/graph/entities").param("q", "hc130").param("org", "PUBLIC"), BIZ, "PUBLIC", null).path("items").toString())
                .contains("HC-130J Listtest");
        JsonNode w = data(get("/graph/entities").param("q", "williams listtest").param("org", "PUBLIC"), BIZ, "PUBLIC", null);
        assertThat(w.path("items").get(0).path("label").asText()).isEqualTo("Williams Listtest Tug"); // 名称开头相同的在前
        assertThat(w.path("items").get(0).has("relation_count")).isTrue();
        assertThat(data(get("/graph/entities").param("q", "listtest").param("type", "aircraft").param("org", "PUBLIC"), BIZ, "PUBLIC", null)
                .path("items")).hasSize(1);
        JsonNode p1 = data(get("/graph/entities").param("q", "listtest").param("org", "PUBLIC").param("limit", "1"), BIZ, "PUBLIC", null);
        assertThat(p1.path("items")).hasSize(1);
        assertThat(p1.path("has_more").asBoolean()).isTrue();
        assertThat(p1.path("total").asInt()).isEqualTo(3);
        // 组织成员看得到公共和本组织的；不传 org 时两者都有
        assertThat(data(get("/graph/entities").param("q", "williams listtest"), A_MEMBER, null, null).path("items").toString())
                .contains("Org Listtest", "Hershel");
        call(get("/graph/entities").param("limit", "500"), A_MEMBER, null, null, 400);
    }

    /** 属性按来源保存（R5-P04）：多个来源的值并存、冲突可见；编辑不整体覆盖；重新处理撤回旧抽取值；合并复制、拆分删回。 */
    @Test
    void propertyValuesKeepEverySourceAndShowConflicts() throws Exception {
        String asset = storedAsset("ORG-A", "Flag report", "body");
        Map<String, Object> mr = machineResult("pv-v1", "Captain Pv");
        mr.put("mentions", List.of(Map.of("ref", "m1", "segment_seq", 0, "text", "Captain Pv", "entity_type", "person"),
                Map.of("ref", "m2", "segment_seq", 0, "text", "the ship", "entity_type", "vessel",
                        "properties", Map.of("flag", "IR", "tonnage", 5000, "junk", List.of(1)))));
        mr.put("assertions", List.of());
        data(put("/assets/" + asset + "/machine-results/PV1"), MODEL, "ORG-A", mr);
        Map<String, Object> men = admin.queryForMap("SELECT id, properties::text AS p FROM da_mention WHERE task_id = 'PV1' AND entity_type = 'vessel'");
        String mention = (String) men.get("id");
        assertThat((String) men.get("p")).contains("IR", "5000").doesNotContain("junk");

        // 分析员建船，船旗 CN（人工）；融合写入抽取值：船旗 IR（可靠度 B）、吨位；不符合本体的抽取值跳过，不拒绝整批
        String ship = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("v", "vessel", "Pv Ship", Map.of(), Map.of("flag", "CN"))),
                List.of(), List.of())).path("entities").get(0).path("id").asText();
        Map<String, Object> ch = changes(List.of(), List.of(), List.of());
        ch.put("property_values", List.of(
                Map.of("entity", Map.of("id", ship), "property", "flag", "value", "IR", "kind", "extracted", "asset_id", asset,
                        "mention_id", mention, "reliability", "B"),
                Map.of("entity", Map.of("id", ship), "property", "tonnage", "value", 5000, "kind", "extracted", "asset_id", asset, "mention_id", mention),
                Map.of("entity", Map.of("id", ship), "property", "flag", "value", "XX", "kind", "extracted", "asset_id", asset, "mention_id", mention)));
        JsonNode r = data(post("/graph/changes"), BIZ, "ORG-A", ch);
        assertThat(r.path("property_value_ids")).hasSize(2);
        assertThat(r.path("property_values_skipped").asInt()).isEqualTo(1);
        // 同一来源重复写入不产生新值
        assertThat(data(post("/graph/changes"), BIZ, "ORG-A", ch).path("property_value_ids").toString()).isEqualTo(r.path("property_value_ids").toString());
        JsonNode e = data(get("/graph/entities/" + ship), A_MEMBER, null, null);
        assertThat(e.path("properties").path("flag").asText()).isEqualTo("CN"); // 人工录入优先
        assertThat(e.path("properties").path("tonnage").asInt()).isEqualTo(5000);
        assertThat(e.path("property_conflicts").path("flag").asInt()).isEqualTo(2);
        JsonNode pv = data(get("/graph/entities/" + ship + "/property-values"), A_MEMBER, null, null);
        assertThat(pv).hasSize(3);
        JsonNode ir = find(pv, "value", "IR");
        assertThat(ir.path("source_kind").asText()).isEqualTo("extracted");
        assertThat(ir.path("asset_id").asText()).isEqualTo(asset);
        assertThat(ir.path("reliability").asText()).isEqualTo("B");
        assertThat(ir.path("displayed").asBoolean()).isFalse();
        assertThat(find(pv, "value", "CN").path("displayed").asBoolean()).isTrue();
        // 人工录入的值不符合本体：整批拒绝
        Map<String, Object> badManual = changes(List.of(), List.of(), List.of());
        badManual.put("property_values", List.of(Map.of("entity", Map.of("id", ship), "property", "nonexistent", "value", "x")));
        call(post("/graph/changes"), BIZ, "ORG-A", badManual, 400);

        // 编辑：船旗改为 US，取代之前的人工值 CN；抽取值 IR 保留
        int ver = data(get("/graph/entities/" + ship), A_MEMBER, null, null).path("version").asInt();
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(Map.of("id", ship, "expected_version", ver, "type", "vessel",
                "properties", Map.of("flag", "US", "tonnage", 5000))), List.of(), List.of()));
        e = data(get("/graph/entities/" + ship), A_MEMBER, null, null);
        assertThat(e.path("properties").path("flag").asText()).isEqualTo("US");
        JsonNode active = data(get("/graph/entities/" + ship + "/property-values"), A_MEMBER, null, null);
        assertThat(active.toString()).contains("\"US\"", "\"IR\"").doesNotContain("\"CN\"");
        assertThat(data(get("/graph/entities/" + ship + "/property-values").param("include_retracted", "true"), A_MEMBER, null, null)
                .toString()).contains("\"CN\"");
        // 撤回抽取值 IR：冲突消失
        Map<String, Object> rt = changes(List.of(), List.of(), List.of());
        rt.put("retract_property_values", List.of(Map.of("id", find(active, "value", "IR").path("id").asText(), "reason", "误抽")));
        assertThat(data(post("/graph/changes"), BIZ, "ORG-A", rt).path("retracted_property_value_ids")).hasSize(1);
        assertThat(data(get("/graph/entities/" + ship), A_MEMBER, null, null).path("property_conflicts").size()).isZero();

        // 重新处理：新结果没有给出的旧抽取值（吨位）保留（模型输出有波动，漏掉不等于否定）
        Map<String, Object> mr2 = machineResult("pv-v2", "Captain Pv");
        mr2.put("assertions", List.of());
        data(put("/assets/" + asset + "/machine-results/PV2"), MODEL, "ORG-A", mr2);
        e = data(get("/graph/entities/" + ship), A_MEMBER, null, null);
        assertThat(e.path("properties").path("tonnage").asInt()).isEqualTo(5000);
        assertThat(e.path("properties").path("flag").asText()).isEqualTo("US");
        // 新结果给出不同的值：旧任务的值撤回，新值显示；同一次结果里的值不互相取代
        String newMention = admin.queryForObject("SELECT id FROM da_mention WHERE task_id = 'PV2' LIMIT 1", String.class);
        Map<String, Object> re = changes(List.of(), List.of(), List.of());
        re.put("property_values", List.of(Map.of("entity", Map.of("id", ship), "property", "tonnage", "value", 6000, "kind", "extracted",
                "asset_id", asset, "mention_id", newMention)));
        data(post("/graph/changes"), BIZ, "ORG-A", re);
        e = data(get("/graph/entities/" + ship), A_MEMBER, null, null);
        assertThat(e.path("properties").path("tonnage").asInt()).isEqualTo(6000);
        assertThat(e.path("property_conflicts").has("tonnage")).isFalse();
        assertThat(data(get("/graph/entities/" + ship + "/property-values").param("include_retracted", "true"), A_MEMBER, null, null)
                .toString()).contains("新结果给出了不同的值");

        // 合并：被合并实体的值连同来源复制过来，冲突可见；拆分后删回
        String twin = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("t", "vessel", "Pv Twin", Map.of(), Map.of("flag", "CN"))),
                List.of(), List.of())).path("entities").get(0).path("id").asText();
        ver = data(get("/graph/entities/" + ship), A_MEMBER, null, null).path("version").asInt();
        data(post("/graph/entities/" + ship + "/merge"), BIZ, "ORG-A", Map.of("merge_ids", List.of(twin), "expected_version", ver, "reason", "same"));
        e = data(get("/graph/entities/" + ship), A_MEMBER, null, null);
        assertThat(e.path("property_conflicts").path("flag").asInt()).isEqualTo(2);
        assertThat(find(data(get("/graph/entities/" + ship + "/property-values"), A_MEMBER, null, null), "value", "CN")
                .path("merged_from").asText()).isEqualTo(twin);
        data(post("/graph/entities/" + ship + "/split"), BIZ, "ORG-A", Map.of("merged_id", twin, "expected_version", e.path("version").asInt(),
                "reason", "different"));
        assertThat(data(get("/graph/entities/" + ship), A_MEMBER, null, null).path("property_conflicts").size()).isZero();
        assertThat(data(get("/graph/entities/" + twin), A_MEMBER, null, null).path("properties").path("flag").asText()).isEqualTo("CN");
    }

    /** 否决记忆（Z49）：消歧默认不返回已否决的实体，融合要求时（include_denied）返回，并标明状态。 */
    @Test
    void resolveReturnsDeniedEntitiesOnlyWhenAsked() throws Exception {
        String id = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("g", "person", "Denied Ghost", Map.of(), Map.of())),
                List.of(), List.of())).path("entities").get(0).path("id").asText();
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(Map.of("id", id, "expected_version", 1, "state", "denied")),
                List.of(), List.of()));
        assertThat(data(get("/graph/resolve").param("names", "Denied Ghost"), A_MEMBER, null, null)).isEmpty();
        JsonNode r = data(get("/graph/resolve").param("names", "Denied Ghost").param("include_denied", "true"), A_MEMBER, null, null);
        assertThat(r).hasSize(1);
        assertThat(r.get(0).path("entity").path("state").asText()).isEqualTo("denied");
    }

    /** 第 3 批实测第 27 项（Z50）：两次融合几乎同时为同一对实体建同一类型的关系，只留一条，第二次沿用已有关系。 */
    @Test
    void concurrentFusionsReuseOneRelation() throws Exception {
        JsonNode ends = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("v", "vessel", "Race Ship", Map.of(), Map.of()),
                entity("u", "unit", "Race Unit", Map.of(), Map.of())), List.of(), List.of()));
        String v = ends.path("entities").get(0).path("id").asText();
        String u = ends.path("entities").get(1).path("id").asText();
        Map<String, Object> body = changes(List.of(), List.of(Map.of("ref", "r", "source", Map.of("id", v), "target", Map.of("id", u),
                "type", "operated_by")), List.of());
        java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        List<java.util.concurrent.Future<String>> fs = new ArrayList<>();
        for (int k = 0; k < 2; k++) {
            fs.add(pool.submit(() -> {
                barrier.await();
                return data(post("/graph/changes"), BIZ, "ORG-A", body).path("relations").get(0).path("id").asText();
            }));
        }
        String a = fs.get(0).get(30, java.util.concurrent.TimeUnit.SECONDS);
        String c = fs.get(1).get(30, java.util.concurrent.TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(a).isEqualTo(c);
        assertThat(admin.queryForObject("SELECT count(*) FROM gr_relation WHERE source_entity_id = ? AND target_entity_id = ?",
                Integer.class, v, u)).isEqualTo(1);
    }

    /** 阶段 2（评审 Z48）：证据的素材时间维护关系和两端实体的观测时间；旧素材今天入库，不出现在“近 7 天”。 */
    @Test
    void evidenceTimesDriveObservedTimeAndTheTimeFilter() throws Exception {
        String asset = storedAsset("ORG-A", "Old cable", "body");
        Instant old = Instant.parse("2023-05-01T00:00:00Z");
        Instant later = Instant.parse("2023-06-10T00:00:00Z");
        JsonNode r = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("v", "vessel", "Seen Ship", Map.of(), Map.of()),
                entity("u", "unit", "Seen Unit", Map.of(), Map.of())), List.of(relation("r", "v", "operated_by", "u")),
                List.of(Map.of("relation", Map.of("ref", "r"), "asset_id", asset, "source_family", "osint", "captured_at", later.toString()))));
        String rel = r.path("relations").get(0).path("id").asText();
        String v = r.path("entities").get(0).path("id").asText();
        int version = admin.queryForObject("SELECT version FROM gr_relation WHERE id = ?", Integer.class, rel);
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(),
                List.of(Map.of("relation", Map.of("id", rel), "asset_id", asset, "source_family", "osint", "captured_at", old.toString()))));
        Map<String, Object> seen = admin.queryForMap("SELECT first_seen, last_seen, version FROM gr_relation WHERE id = ?", rel);
        assertThat(((java.sql.Timestamp) seen.get("first_seen")).toInstant()).isEqualTo(old);
        assertThat(((java.sql.Timestamp) seen.get("last_seen")).toInstant()).isEqualTo(later);
        assertThat(seen.get("version")).isEqualTo(version);                     // 不升版本
        assertThat(admin.queryForObject("SELECT first_seen FROM gr_entity WHERE id = ?", java.sql.Timestamp.class, v).toInstant())
                .isEqualTo(old);
        JsonNode recent = data(post("/graph/subgraph"), BIZ, "ORG-A", Map.of("seed_ids", List.of(v), "depth", 1,
                "from", Instant.now().minus(Duration.ofDays(7)).toString()));
        assertThat(recent.path("edges")).isEmpty();
        JsonNode then = data(post("/graph/subgraph"), BIZ, "ORG-A", Map.of("seed_ids", List.of(v), "depth", 1,
                "from", "2023-05-15T00:00:00Z", "to", "2023-05-20T00:00:00Z"));
        assertThat(then.path("edges")).hasSize(1);
    }

    /** 阶段 2（评审 Z49）：被否决的机器关系不会因为新素材“复活”，证据挂到被否决的那条上；分析员手工新建不受影响。 */
    @Test
    void deniedMachineRelationsStayDenied() throws Exception {
        String asset = storedAsset("ORG-A", "Repost", "body");
        JsonNode ends = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("v", "vessel", "Deny Ship", Map.of(), Map.of()),
                entity("u", "unit", "Deny Unit", Map.of(), Map.of())), List.of(), List.of()));
        String v = ends.path("entities").get(0).path("id").asText();
        String u = ends.path("entities").get(1).path("id").asText();
        Map<String, Object> machine = new LinkedHashMap<>(Map.of("ref", "r", "source", Map.of("id", v), "target", Map.of("id", u),
                "type", "operated_by", "state", "system_discovered"));
        String rel = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(machine), List.of()))
                .path("relations").get(0).path("id").asText();
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", rel, "expected_version", 1, "state", "denied")),
                List.of()));
        JsonNode again = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(machine),
                List.of(Map.of("relation", Map.of("ref", "r"), "asset_id", asset, "source_family", "osint"))));
        assertThat(again.path("relations").get(0).path("id").asText()).isEqualTo(rel);
        assertThat(again.path("relations").get(0).path("denied").asBoolean()).isTrue();
        assertThat(admin.queryForObject("SELECT state FROM gr_relation WHERE id = ?", String.class, rel)).isEqualTo("denied");
        assertThat(admin.queryForObject("SELECT count(*) FROM gr_evidence WHERE relation_id = ?", Integer.class, rel)).isEqualTo(1);
        Map<String, Object> manual = new LinkedHashMap<>(machine);
        manual.put("state", "analyst_confirmed");
        assertThat(data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(manual), List.of()))
                .path("relations").get(0).path("id").asText()).isNotEqualTo(rel);
    }

    /** 阶段 2（评审 R5-P08）：修改关系时只移动本素材的证据，原关系和其他素材的证据保持不变。 */
    @Test
    void movingOneAssetsEvidenceLeavesTheOriginalRelation() throws Exception {
        String a1 = storedAsset("ORG-A", "Report one", "body");
        String a2 = storedAsset("ORG-A", "Report two", "body");
        JsonNode r = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("v", "vessel", "Move Ship", Map.of(), Map.of()),
                entity("u", "unit", "Move Unit", Map.of(), Map.of()), entity("w", "unit", "Other Unit", Map.of(), Map.of())),
                List.of(relation("r", "v", "operated_by", "u")),
                List.of(Map.of("relation", Map.of("ref", "r"), "asset_id", a1, "source_family", "osint"),
                        Map.of("relation", Map.of("ref", "r"), "asset_id", a2, "source_family", "osint"))));
        String rel = r.path("relations").get(0).path("id").asText();
        String v = r.path("entities").get(0).path("id").asText();
        String w = r.path("entities").get(2).path("id").asText();
        Map<String, Object> body = changes(List.of(), List.of(Map.of("ref", "new", "source", Map.of("id", v), "target", Map.of("id", w),
                "type", "operated_by")), List.of());
        body.put("move_evidence", List.of(Map.of("from", Map.of("id", rel), "asset_id", a1, "to", Map.of("ref", "new"))));
        String moved = data(post("/graph/changes"), BIZ, "ORG-A", body).path("relations").get(0).path("id").asText();
        assertThat(admin.queryForObject("SELECT state FROM gr_relation WHERE id = ?", String.class, rel)).isNotEqualTo("denied");
        assertThat(admin.queryForList("SELECT asset_id FROM gr_evidence WHERE relation_id = ? AND voided_at IS NULL", String.class, rel))
                .containsExactly(a2);
        assertThat(admin.queryForList("SELECT asset_id || ':' || kind FROM gr_evidence WHERE relation_id = ? AND voided_at IS NULL",
                String.class, moved)).containsExactly(a1 + ":manual");
        // 本素材在原关系上没有证据时拒绝
        Map<String, Object> again = changes(List.of(), List.of(), List.of());
        again.put("move_evidence", List.of(Map.of("from", Map.of("id", rel), "asset_id", a1, "to", Map.of("id", moved))));
        call(post("/graph/changes"), BIZ, "ORG-A", again, 400);
    }

    /** 阶段 2（评审 Z48）：有时效的关系换了对象时提示“可能已变更”；旧关系填了结束时间后不再提示。 */
    @Test
    void newTemporalRelationFlagsAnOpenOneToAnotherObject() throws Exception {
        JsonNode e = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("v", "vessel", "Moving Ship", Map.of(), Map.of()),
                entity("p1", "unit", "Port One", Map.of(), Map.of()), entity("p2", "unit", "Port Two", Map.of(), Map.of()),
                entity("p3", "unit", "Port Three", Map.of(), Map.of())), List.of(), List.of()));
        String v = e.path("entities").get(0).path("id").asText();
        String p1 = e.path("entities").get(1).path("id").asText();
        String p2 = e.path("entities").get(2).path("id").asText();
        String p3 = e.path("entities").get(3).path("id").asText();
        JsonNode first = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("ref", "r", "source", Map.of("id", v),
                "target", Map.of("id", p1), "type", "located_at", "valid_from", "2026-01-01T00:00:00Z")), List.of()));
        String old = first.path("relations").get(0).path("id").asText();
        assertThat(first.path("relations").get(0).has("possibly_changed")).isFalse();
        JsonNode second = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("ref", "r", "source", Map.of("id", v),
                "target", Map.of("id", p2), "type", "located_at", "valid_from", "2026-06-01T00:00:00Z")), List.of()));
        assertThat(second.path("relations").get(0).path("possibly_changed").toString()).contains(old);
        // 分析员给旧关系填上结束时间
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", old, "expected_version", 1,
                "valid_to", "2026-05-31T23:59:59Z")), List.of()));
        String newer = second.path("relations").get(0).path("id").asText();
        data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("id", newer, "expected_version", 1,
                "valid_to", "2026-09-30T23:59:59Z")), List.of()));
        JsonNode third = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(), List.of(Map.of("ref", "r", "source", Map.of("id", v),
                "target", Map.of("id", p3), "type", "located_at")), List.of()));
        assertThat(third.path("relations").get(0).has("possibly_changed")).isFalse();
    }

    /** 第 3 批实测第 27 项：Neo4j 不可用时图查询照常返回（在库中遍历），不再 500。 */
    @Test
    void graphQueriesWorkWhenNeo4jIsDown() throws Exception {
        JsonNode ends = data(post("/graph/changes"), BIZ, "ORG-A", changes(List.of(entity("v", "vessel", "Neo Down Ship", Map.of(), Map.of()),
                entity("u", "unit", "Neo Down Unit", Map.of(), Map.of())), List.of(relation("r", "v", "operated_by", "u")), List.of()));
        String v = ends.path("entities").get(0).path("id").asText();
        graphQuery.setNeo4j(new com.basira.data.projection.Neo4jIndex(new com.basira.data.projection.HttpJson("http://127.0.0.1:9", null,
                Duration.ofSeconds(1), json), admin, "neo4j"));
        try {
            JsonNode sub = data(post("/graph/subgraph"), BIZ, "ORG-A", Map.of("seed_ids", List.of(v), "depth", 1));
            assertThat(sub.path("edges")).hasSize(1);
        } finally {
            graphQuery.setNeo4j(null);
        }
    }

    /** 第 3 批实测第 28 项：发布事件只到消费组中的一个实例；其他实例看共享的 da_ontology，30 秒内跟上。 */
    @Test
    void otherInstancesPickUpAPublishedOntologyFromTheSharedTable() throws Exception {
        OntologyStore other = new OntologyStore(admin, null, json, CLOCK);
        int before = other.current().version();
        other.current(); // 记下核对时间
        admin.update("""
                INSERT INTO da_ontology (version, body, fetched_at) VALUES (?, ?::jsonb, now())
                ON CONFLICT (version) DO UPDATE SET body = excluded.body""", before + 1, json.writeValueAsString(ontology(before + 1)));
        try {
            assertThat(other.current().version()).isEqualTo(before);
            CLOCK.set(Instant.now().plus(Duration.ofSeconds(31)));
            assertThat(other.current().version()).isEqualTo(before + 1);
        } finally {
            CLOCK.set(null);
            admin.update("DELETE FROM da_ontology WHERE version = ?", before + 1);
            ontologyStore.reset();
        }
    }

    // ================================================================ 知识库、组织归档

    @Test
    void knowledgeBaseIngestsSearchesAndFollowsReports() throws Exception {
        String admin = token("A-ADM", "ORG-A", "ORG_ADMIN");
        String text = "# 概述\n\n东海方向的无人机活动在十一月明显增加，主要集中在夜间。\n\n"
                + "# 研判\n\n" + "补给船队的航线调整与无人机活动有关。".repeat(60);
        JsonNode doc = data(post("/kb/documents"), admin, "ORG-A", Map.of("title", "东海态势简报", "text", text,
                "tags", List.of("态势", "无人机")));
        String docId = doc.path("id").asText();
        assertThat(doc.path("chunks").asInt()).isGreaterThan(1);
        // 成员不能上传
        call(post("/kb/documents"), A_MEMBER, "ORG-A", Map.of("title", "x", "text", "yy"), 403);
        // 密级只能取密级表中的值（评审 Z03）
        call(post("/kb/documents"), admin, "ORG-A", Map.of("title", "x", "text", "yy", "classification", "机密"), 400);

        // 关键词检索：本组织可见，其他组织不可见
        JsonNode hits = data(post("/kb/search"), A_MEMBER, "ORG-A", Map.of("q", "无人机活动", "mode", "keyword"));
        assertThat(hits.path("items").size()).isGreaterThan(0);
        assertThat(hits.path("items").get(0).path("document_id").asText()).isEqualTo(docId);
        assertThat(hits.path("items").get(0).path("heading").asText()).isIn("概述", "研判");
        // 中文不分词：检索词与原文用字不完全相同（“夜间无人机增多” 对 “无人机活动……明显增加，主要集中在夜间”）
        JsonNode loose = data(post("/kb/search"), A_MEMBER, "ORG-A", Map.of("q", "夜间无人机增多", "mode", "keyword"));
        assertThat(loose.path("items").get(0).path("heading").asText()).isEqualTo("概述");
        // 检索是只读的：模型引擎（智能问答）调用时不带 Idempotency-Key
        MvcResult noKey = mvc.perform(post("/kb/search").header("Authorization", "Bearer " + A_MEMBER)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("q", "无人机活动", "mode", "keyword"))))
                .andReturn();
        assertThat(noKey.getResponse().getStatus()).as(noKey.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        MvcResult writeNoKey = mvc.perform(post("/kb/documents").header("Authorization", "Bearer " + A_MEMBER)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("title", "x", "text", "x")))).andReturn();
        assertThat(writeNoKey.getResponse().getStatus()).isEqualTo(400);
        // 框架判定的客户端错误不当作系统错误：路径不存在 404、请求体无法解析 400
        assertThat(call(get("/no-such-path"), A_MEMBER, "ORG-A", null, 404).path("code").asText()).isEqualTo("SDK-NOTFOUND-0001");
        MvcResult badJson = mvc.perform(post("/kb/search").header("Authorization", "Bearer " + A_MEMBER)
                .contentType(MediaType.APPLICATION_JSON).content("{not json")).andReturn();
        assertThat(badJson.getResponse().getStatus()).isEqualTo(400);
        assertThat(data(post("/kb/search"), B_MEMBER, "ORG-B", Map.of("q", "无人机活动", "mode", "keyword"))
                .path("items")).isEmpty();
        // 混合检索在未启用 pgvector 时退回关键词
        assertThat(data(post("/kb/search"), A_MEMBER, "ORG-A", Map.of("q", "补给船队")).path("mode").asText()).isEqualTo("keyword");

        // 模型引擎不可用时退回领取，不计次数
        STUB.modelDown = true;
        try {
            assertThat(knowledge.embedPending(32)).isZero();
        } finally {
            STUB.modelDown = false;
        }
        assertThat(this.admin.queryForObject("SELECT max(embed_attempts) FROM kb_chunk WHERE document_id = ?", Integer.class, docId)).isZero();
        this.admin.update("UPDATE kb_chunk SET embed_retry_at = NULL WHERE document_id = ?", docId);
        // 后台生成段落向量（在段落所属组织的上下文中调用模型引擎）
        while (knowledge.embedPending(32) > 0) {
            // 处理完
        }
        assertThat(data(get("/kb/documents/" + docId), A_MEMBER, "ORG-A", null).path("embedded_chunks").asInt())
                .isEqualTo(doc.path("chunks").asInt());
        assertThat(this.admin.queryForObject("SELECT count(*) FROM da_embedding WHERE owner_type = 'kb_chunk' AND org_id = 'ORG-A'",
                Integer.class)).isEqualTo(doc.path("chunks").asInt());

        // 停用后不再被检索
        data(post("/kb/documents/" + docId + "/disable"), admin, "ORG-A", Map.of("reason", "过时"));
        assertThat(data(post("/kb/search"), A_MEMBER, "ORG-A", Map.of("q", "无人机活动", "mode", "keyword")).path("items")).isEmpty();
        data(post("/kb/documents/" + docId + "/enable"), admin, "ORG-A", Map.of());

        // 签发的报告进入签发组织的知识库；撤回后停用
        STUB.reports.put("RPT-KB1", Map.of("report_id", "RPT-KB1", "org_id", "ORG-A", "title", "十一月月报",
                "classification", "INTERNAL", "sections", List.of(Map.of("title", "结论", "content", "雷达站维护窗口在每周三。"))));
        intake.handle(Map.of("event_id", "EVT-KB1", "org_id", "ORG-A"), event("EVT-KB1", "biz.report.published", "basira-biz",
                "ORG-A", Map.of("report_id", "RPT-KB1", "title", "十一月月报")));
        assertThat(STUB.reportOrgHeader.get("RPT-KB1")).isEqualTo("ORG-A");
        JsonNode rh = data(post("/kb/search"), A_MEMBER, "ORG-A", Map.of("q", "雷达站维护", "mode", "keyword"));
        assertThat(rh.path("items").get(0).path("source_type").asText()).isEqualTo("REPORT");
        assertThat(rh.path("items").get(0).path("heading").asText()).isEqualTo("结论");
        intake.handle(Map.of("event_id", "EVT-KB2", "org_id", "ORG-A"), event("EVT-KB2", "biz.report.revoked", "basira-biz",
                "ORG-A", Map.of("report_id", "RPT-KB1")));
        assertThat(data(post("/kb/search"), A_MEMBER, "ORG-A", Map.of("q", "雷达站维护", "mode", "keyword")).path("items")).isEmpty();
        // 其他服务伪造的报告事件被忽略
        assertThat(intake.handle(Map.of("event_id", "EVT-KB3", "org_id", "ORG-A"), event("EVT-KB3", "biz.report.published",
                "basira-source", "ORG-A", Map.of("report_id", "RPT-KB1")))).isFalse();
    }

    @Test
    void archivedOrganizationIsReadOnly() throws Exception {
        String admin = token("C-ADM", "ORG-C", "ORG_ADMIN");
        data(post("/kb/documents"), admin, "ORG-C", Map.of("title", "资料", "text", "归档前写入的资料内容"));
        intake.handle(Map.of("event_id", "EVT-ARC1", "org_id", "PLATFORM"), event("EVT-ARC1", "iam.org.archived", "basira-iam",
                "PLATFORM", Map.of("org_id", "ORG-C")));
        assertThat(call(post("/kb/documents"), admin, "ORG-C", Map.of("title", "新资料", "text", "归档后写入"), 403)
                .path("code").asText()).isEqualTo("DATA-ORG-0002");
        // 数据保留可读，知识库资料停用
        JsonNode list = data(get("/kb/documents"), token("C-M", "ORG-C", "MEMBER"), "ORG-C", null);
        assertThat(list.get(0).path("status").asText()).isEqualTo("DISABLED");
        // 只接受账号权限服务发出的归档事件
        assertThatThrownBy(() -> intake.handle(Map.of("event_id", "EVT-ARC2", "org_id", "PLATFORM"), event("EVT-ARC2",
                "iam.org.archived", "basira-biz", "PLATFORM", Map.of("org_id", "ORG-A")))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void chunkingKeepsHeadingsAndBoundsSize() {
        String body = "第一章 总则\n\n" + "这是一句话。".repeat(400) + "\n\n二、附则\n\n短段落";
        var chunks = com.basira.data.kb.KnowledgeServiceAccess.chunk(body);
        assertThat(chunks).allSatisfy(c -> assertThat(c[1].length()).isLessThanOrEqualTo(1200));
        assertThat(chunks.get(0)[0]).isEqualTo("第一章 总则");
        assertThat(chunks.get(chunks.size() - 1)[0]).isEqualTo("二、附则");
        assertThat(chunks.get(chunks.size() - 1)[1]).isEqualTo("短段落");
    }

    // ================================================================ 工具

    static final String SOURCE = serviceToken("basira-source", "data.raw:write", "data.public:write", "data.content:read");
    static final String SOURCE_NO_PUBLIC = serviceToken("basira-source-x", "data.raw:write", "data.content:read");
    static final String MODEL = serviceToken("basira-model", "data.machine:write", "data.public:write", "data.content:read");
    static final String BIZ = serviceToken("basira-biz", "data.graph:write", "data.graph:promote", "data.public:write", "data.content:read",
            "data.asset:archive", "data.asset:correct", "data.transcript:write");
    static final String A_MEMBER = token("A-M1", "ORG-A", "MEMBER");
    static final String B_MEMBER = token("B-M1", "ORG-B", "MEMBER");

    static String serviceToken(String sub, String... perms) {
        Instant now = Instant.now();
        Map<String, Object> c = new HashMap<>();
        c.put("iss", "basira-iam");
        c.put("sub", sub);
        c.put("jti", "J-" + System.nanoTime());
        c.put("acct_type", "SERVICE");
        c.put("svc_perms", List.of(perms));
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plusSeconds(7200)));
        return new TokenSigner(KEY).sign(c);
    }

    static String token(String sub, String org, String role) {
        Instant now = Instant.now();
        Map<String, Object> c = new HashMap<>();
        c.put("iss", "basira-iam");
        c.put("sub", sub);
        c.put("jti", "J-" + System.nanoTime());
        c.put("sid", "SES-" + sub);
        c.put("acct_type", "ORG");
        c.put("org_id", org);
        c.put("org_type", "PUBLIC".equals(org) ? "PUBLIC" : "TENANT");
        c.put("roles", List.of(org + ":" + role));
        c.put("authz_ver", 1);
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plusSeconds(7200)));
        return new TokenSigner(KEY).sign(c);
    }

    @Test
    void geoLayersAreWrittenPerDayAndReadableByAllOrgs() throws Exception {
        java.util.function.Function<String, Map<String, Object>> cell = h -> Map.of("h3", h, "metrics",
                h.endsWith("1") ? Map.of("good", 80, "bad", 20, "degraded_ratio", 0.2) : new java.util.HashMap<>(Map.of("good", 5, "bad", 1)));
        Map<String, Object> day1 = Map.of("source_id", "SRC-GPSJAM", "cells",
                List.of(cell.apply("841f91dfffffff1"), cell.apply("841f925ffffffff")));
        JsonNode put = data(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/geo-layers/gnss_degradation/days/2026-12-15"),
                SOURCE, "PUBLIC", day1);
        assertThat(put.path("cells").asInt()).isEqualTo(2);
        // 业务组织可读；按降级比例排序；没有 h3 扩展时没有几何
        JsonNode got = data(get("/geo-layers/gnss_degradation").param("day", "2026-12-15"), A_MEMBER, null, null);
        assertThat(got.path("cells")).hasSize(2);
        assertThat(got.path("geometry").asBoolean()).isFalse();
        assertThat(got.path("cells").get(0).path("metrics").path("degraded_ratio").asDouble()).isEqualTo(0.2);
        assertThat(got.path("cells").get(0).path("org_id").asText()).isEqualTo("PUBLIC");
        assertThat(data(get("/geo-layers/gnss_degradation").param("day", "2026-12-15").param("min_ratio", "0.1"), A_MEMBER, null, null)
                .path("cells")).hasSize(1);
        assertThat(data(get("/geo-layers/gnss_degradation").param("day", "2026-12-15").param("bbox", "50,20,60,30"), A_MEMBER, null, null)
                .path("bbox_ignored").asBoolean()).isTrue();
        // 同一天再次写入：整体替换
        data(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/geo-layers/gnss_degradation/days/2026-12-15"),
                SOURCE, "PUBLIC", Map.of("source_id", "SRC-GPSJAM", "cells", List.of(cell.apply("841f925ffffffff"))));
        JsonNode days = data(get("/geo-layers/gnss_degradation/days"), A_MEMBER, null, null);
        assertThat(days.get(0).path("day").asText()).isEqualTo("2026-12-15");
        assertThat(days.get(0).path("cells").asInt()).isEqualTo(1);
        // 校验：格子编号、指标类型、图层名
        call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/geo-layers/gnss_degradation/days/2026-12-16"),
                SOURCE, "PUBLIC", Map.of("source_id", "S", "cells", List.of(Map.of("h3", "zz", "metrics", Map.of()))), 400);
        call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/geo-layers/gnss_degradation/days/2026-12-16"),
                SOURCE, "PUBLIC", Map.of("source_id", "S", "cells", List.of(Map.of("h3", "841f925ffffffff", "metrics",
                        Map.of("note", "text")))), 400);
        call(get("/geo-layers/Bad-Layer").param("day", "2026-12-15"), A_MEMBER, null, null, 400);
        // 没有公共写入权限不能写公共图层
        call(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/geo-layers/gnss_degradation/days/2026-12-16"),
                SOURCE_NO_PUBLIC, "PUBLIC", Map.of("source_id", "S", "cells", List.of()), 403);
    }

    JsonNode call(MockHttpServletRequestBuilder req, String token, String org, Object body, int status) throws Exception {
        req.header("Authorization", "Bearer " + token).header("Idempotency-Key", "K-" + System.nanoTime());
        if (org != null) {
            req.header("X-Basira-Org-Id", org);
        }
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        }
        MvcResult r = mvc.perform(req).andReturn();
        String s = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(r.getResponse().getStatus()).as(s).isEqualTo(status);
        return s.isEmpty() ? null : json.readTree(s);
    }

    JsonNode data(MockHttpServletRequestBuilder req, String token, String org, Object body) throws Exception {
        return call(req, token, org, body, 200).path("data");
    }

    int upload(String url, String content) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).PUT(HttpRequest.BodyPublishers.ofString(content)).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    /** 登记、上传、完成一个文本素材，返回 ID。 */
    String storedAsset(String org, String title, String body) throws Exception {
        String content = "{\"title\":\"" + title + "\",\"body\":\"" + body + "\",\"n\":" + System.nanoTime() + "}";
        JsonNode t = data(post("/assets"), SOURCE, org, textAsset(Digests.sha256Hex(content.getBytes(StandardCharsets.UTF_8)), title));
        upload(t.path("upload_url").asText(), content);
        data(post("/assets/" + t.path("id").asText() + "/complete"), SOURCE, org, Map.of());
        return t.path("id").asText();
    }

    static Map<String, Object> textAsset(String hash, String title) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source_type", "news");
        m.put("source_id", "SRC-RSS");
        m.put("source_ref", "https://example.org/" + hash.substring(0, 8));
        m.put("title", title);
        m.put("language", "en");
        m.put("captured_at", Instant.now().minusSeconds(60).toString());
        m.put("content_hash", hash);
        m.put("mime_type", "application/json");
        m.put("classification", "UNCLASSIFIED");
        m.put("geo", Map.of("lat", 33.3, "lng", 44.4));
        m.put("metadata", Map.of("url", "https://example.org"));
        return m;
    }

    static Map<String, Object> uploadAsset(String fileName) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source_type", "document");
        m.put("title", fileName);
        m.put("captured_at", Instant.now().toString());
        m.put("mime_type", "application/pdf");
        m.put("classification", "INTERNAL");
        m.put("status", "UPLOADING");
        m.put("upload_ttl_seconds", 900);
        m.put("metadata", Map.of("file_name", fileName, "uploader_id", "A-M1"));
        return m;
    }

    static Map<String, Object> point(Instant ts, double lat, double lng) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ts", ts.toString());
        m.put("lat", lat);
        m.put("lng", lng);
        m.put("altitude_ft", 30000);
        m.put("speed_kt", 420.5);
        m.put("callsign", "IRA6521");
        m.put("nacp", 9);
        m.put("source", "adsb.lol");
        m.put("source_id", "SRC-ADSB");
        return m;
    }

    String trackEvent(String id, String producer, List<Map<String, Object>> points) throws Exception {
        return event(id, "source.track.batch", producer, "PUBLIC", Map.of("track_key", "ABC123", "track_kind", "AIR", "points", points));
    }

    String event(String id, String type, String producer, String org, Map<String, Object> data) throws Exception {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("event_id", id);
        env.put("type", type);
        env.put("schema_version", 1);
        env.put("occurred_at", Instant.now().toString());
        env.put("producer", producer);
        env.put("org_id", org);
        env.put("actor", Map.of("type", "SERVICE", "id", "svc:" + producer));
        env.put("data", data);
        return json.writeValueAsString(env);
    }

    static Map<String, Object> machineResult(String modelVersion, String person) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("model_name", "asr");
        m.put("model_version", modelVersion);
        m.put("segments", List.of(Map.of("seq", 0, "start_ms", 0, "end_ms", 3000, "text", person + " reports from the ship",
                "language", "en", "confidence", 0.9, "translation", person + " 从船上报告", "translation_lang", "zh",
                "translations", Map.of("zh", person + " 从船上报告", "ar", person + " يبلغ من السفينة"))));
        m.put("mentions", List.of(
                Map.of("ref", "m1", "segment_seq", 0, "text", person, "entity_type", "person", "confidence", 0.8),
                Map.of("ref", "m2", "segment_seq", 0, "text", "the ship", "entity_type", "vessel", "identifiers", Map.of("mmsi", "412-345-678"))));
        m.put("assertions", List.of(Map.of("subject_ref", "m1", "object_ref", "m2", "relation_type", "aboard", "segment_seq", 0,
                "snippet", person + " reports from the ship", "confidence", 0.7)));
        m.put("embeddings", List.of(Map.of("segment_seq", 0, "model_name", "bge-m3", "vector", List.of(0.1, 0.2, 0.3))));
        return m;
    }

    static JsonNode find(JsonNode list, String field, String value) {
        for (JsonNode n : list) {
            if (value.equals(n.path(field).asText())) {
                return n;
            }
        }
        throw new AssertionError("no " + field + "=" + value + " in " + list);
    }

    static Map<String, Object> changes(List<Map<String, Object>> entities, List<Map<String, Object>> relations,
                                       List<Map<String, Object>> evidence) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("reason", "test");
        m.put("entities", entities);
        m.put("relations", relations);
        m.put("evidence", evidence);
        return m;
    }

    static Map<String, Object> entity(String ref, String type, String label, Map<String, Object> ids, Map<String, Object> props) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ref", ref);
        m.put("type", type);
        m.put("label", label);
        m.put("identifiers", ids);
        m.put("properties", props);
        return m;
    }

    static Map<String, Object> link(String ref, String type, String label, String publicId) {
        Map<String, Object> m = entity(ref, type, label, Map.of(), Map.of());
        m.put("public_entity_id", publicId);
        return m;
    }

    static Map<String, Object> relation(String ref, String source, String type, String target) {
        return Map.of("ref", ref, "source", Map.of("ref", source), "target", Map.of("ref", target), "type", type);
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

    /** 测试用本体（格式即与业务服务约定的接口格式）。 */
    static Map<String, Object> ontology(int version) {
        List<Map<String, Object>> entities = new ArrayList<>(List.of(
                Map.of("code", "platform", "abstract", true, "properties", List.of()),
                Map.of("code", "vessel", "parent", "platform", "properties", List.of(
                        Map.of("code", "mmsi", "data_type", "IDENTIFIER", "strong_identifier", true, "pattern", "[0-9]{9}"),
                        Map.of("code", "flag", "data_type", "ENUM", "enum_values", List.of("CN", "US", "IR")),
                        Map.of("code", "tonnage", "data_type", "NUMBER"))),
                Map.of("code", "warship", "parent", "vessel", "properties", List.of()),
                Map.of("code", "aircraft", "parent", "platform", "properties", List.of(
                        Map.of("code", "icao24", "data_type", "IDENTIFIER", "strong_identifier", true, "pattern", "[0-9A-F]{6}"))),
                Map.of("code", "organization", "aliases", List.of("org"), "properties", List.of()),
                Map.of("code", "unit", "parent", "organization", "properties", List.of()),
                Map.of("code", "person", "properties", List.of(Map.of("code", "phone", "data_type", "TEXT"),
                        Map.of("code", "date_of_birth", "data_type", "DATE"))),
                Map.of("code", "location", "properties", List.of(Map.of("code", "coordinates", "data_type", "COORD"))),
                Map.of("code", "facility", "parent", "location", "properties", List.of())));
        List<Map<String, Object>> relations = List.of(
                Map.of("code", "operated_by", "subject_types", List.of("platform"), "object_types", List.of("organization")),
                Map.of("code", "subordinate_of", "inverse_code", "commands", "subject_types", List.of("unit"),
                        "object_types", List.of("organization")),
                Map.of("code", "communicates_with", "symmetric", true, "subject_types", List.of("organization", "platform", "person"),
                        "object_types", List.of("organization", "platform", "person")),
                Map.of("code", "located_at", "temporal", true, "subject_types", List.of("platform"), "object_types", List.of("organization")));
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("version", version);
        o.put("entity_types", entities);
        o.put("relation_types", relations);
        return o;
    }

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
