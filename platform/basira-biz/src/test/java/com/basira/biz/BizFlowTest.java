package com.basira.biz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.basira.biz.corroboration.CorroborationTasks;
import com.basira.biz.event.EventIntake;
import com.basira.biz.fusion.FusionService;
import com.basira.biz.support.Maintenance;
import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.security.SessionRevocationChecker;
import com.basira.sdk.security.SnapshotPermissionResolver;
import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
 * 端到端：真实启动服务（数据库以受行级安全约束的应用账号连接），账号权限服务、数据/知识服务、通知交付服务由 {@link StubServices}
 * 模拟；事件直接交给 {@link EventIntake}（等同于从 Kafka 收到），定时任务手动调用。对应《业务服务详细设计》第 13 章的测试项。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(BizFlowTest.Beans.class)
class BizFlowTest {

    static final String DB = TestPostgres.createDatabase("biz");
    static final RSAKey KEY;
    static final StubServices STUB;
    static final MutableClock CLOCK = new MutableClock();
    static final AtomicInteger IDS = new AtomicInteger();

    static {
        try {
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
            STUB = new StubServices(KEY);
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
        r.add("biz.data-uri", () -> STUB.uri() + "/data");
        r.add("biz.ntf-uri", () -> STUB.uri() + "/ntf");
        r.add("biz.model-uri", () -> STUB.uri() + "/model");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired EventIntake intake;
    @Autowired com.basira.biz.client.DataClient data;
    @Autowired com.basira.sdk.event.DeadLetterStore deadLetters;
    @Autowired Maintenance maintenance;
    @Autowired com.basira.biz.alert.AlertService alertService;
    @Autowired com.basira.biz.alert.AlertRuleService alertRules;
    @Autowired com.basira.biz.rule.RiskScorer riskScorer;
    @Autowired com.basira.biz.support.OrgScope orgScopeForTest;
    @Autowired org.springframework.transaction.support.TransactionTemplate txForTest;
    @Autowired SnapshotPermissionResolver permissions;
    @Autowired com.basira.biz.track.TrackLinks trackLinks;
    @Autowired com.basira.biz.corroboration.Corroborator corroborator;
    @Autowired com.basira.biz.corroboration.CorroborationWatch corroborationWatch;

    final JdbcTemplate admin = new JdbcTemplate(TestPostgres.adminDataSource(DB));

    @BeforeAll
    void init() throws Exception {
        for (int i = 0; i < 100 && permissions.version() == 0; i++) {
            Thread.sleep(100);
        }
        assertThat(permissions.version()).isEqualTo(1);
        // 公共图谱中已有的船舶
        STUB.putEntity("ENT-P1", "PUBLIC", "vessel", "Sea Star", Map.of("mmsi", "412345678"));
    }

    @BeforeEach
    void reset() {
        CLOCK.set(null);
        STUB.entityFails = false;
    }

    // ------------------------------------------------------------------ 本体

    @Test
    void ontologyPublishNeedsAnotherCurator() throws Exception {
        String cur1 = token("P-CUR1", "PUBLIC", "PUBLIC_CURATOR");
        String cur2 = token("P-CUR2", "PUBLIC", "PUBLIC_CURATOR");
        JsonNode view = data(get("/admin/ontology"), cur1, null);
        assertThat(view.path("published").path("version").asInt()).isEqualTo(1);
        Map<String, Object> content = json.convertValue(view.path("published").path("content"), Map.class);

        // 删除已发布的类型 → 拒绝
        Map<String, Object> removed = new LinkedHashMap<>(content);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> types = new ArrayList<>((List<Map<String, Object>>) content.get("entity_types"));
        removed.put("method_tags", List.of());
        JsonNode rejected = call(put("/admin/ontology"), cur1, Map.of("content", removed), 400);
        assertThat(rejected.path("code").asText()).isEqualTo("BIZ-VALID-0001");
        assertThat(rejected.path("message").asText()).contains("removed");
        // 父类型成环 → 拒绝
        List<Map<String, Object>> cyclic = new ArrayList<>(types);
        cyclic.add(Map.of("code", "loop_a", "parent", "loop_b"));
        cyclic.add(Map.of("code", "loop_b", "parent", "loop_a"));
        Map<String, Object> cyc = new LinkedHashMap<>(content);
        cyc.put("entity_types", cyclic);
        assertThat(call(put("/admin/ontology"), cur1, Map.of("content", cyc), 400).path("message").asText()).contains("parent");

        // 手法没有名称 → 拒绝（设计 3.2：说明和名称给模型和分析员看）
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tags = new ArrayList<>((List<Map<String, Object>>) content.get("method_tags"));
        Map<String, Object> noName = new LinkedHashMap<>(content);
        List<Map<String, Object>> badTags = new ArrayList<>(tags);
        badTags.add(Map.of("code", "ais_dark", "description", "a vessel switches off AIS"));
        noName.put("method_tags", badTags);
        assertThat(call(put("/admin/ontology"), cur1, Map.of("content", noName), 400).path("message").asText()).contains("method_tag");

        // 新增类型 → 草稿第 2 版 → 提交审批
        types.add(Map.of("code", "port", "parent", "location", "names", Map.of("zh", "港口", "en", "Port"), "properties", List.of()));
        Map<String, Object> added = new LinkedHashMap<>(content);
        added.put("entity_types", types);
        JsonNode draft = data(put("/admin/ontology"), cur1, Map.of("content", added, "note", "add port"));
        assertThat(draft.path("version").asInt()).isEqualTo(2);
        assertThat(data(post("/admin/ontology:submit"), cur1, null).path("status").asText()).isEqualTo("PENDING_APPROVAL");
        // 审批期间不能修改
        call(put("/admin/ontology"), cur1, Map.of("content", added, "row_version", 2), 409);
        // 组织账号不能维护本体
        call(get("/admin/ontology"), token("A-REV1", "ORG-A", "REVIEWER"), null, 403);

        // 提交人不是候选人；另一名公共数据管理员审批
        assertThat(data(get("/approvals/todo"), cur1, null)).isEmpty();
        approveAs(cur2, "ontology_publish", "ontology-v2");
        assertThat(data(get("/admin/ontology"), cur1, null).path("published").path("version").asInt()).isEqualTo(2);
        assertThat(outbox("biz.ontology.published")).isNotEmpty();
        // 工作台读取当前发布的本体（任何有工作台权限的账号；附英文名便于前端回退）
        JsonNode wb = data(get("/ontology"), token("A-REV1", "ORG-A", "REVIEWER"), null);
        assertThat(wb.path("version").asInt()).isEqualTo(2);
        assertThat(wb.path("entity_types").isArray()).isTrue();
        assertThat(wb.path("entity_types").get(0).has("names")).isTrue();

        // 服务接口：最新版本（模型引擎用的英文名称）
        JsonNode latest = data(get("/internal/ontology/latest"), serviceToken("basira-model"), "PUBLIC", null);
        assertThat(latest.path("version").asInt()).isEqualTo(2);
        assertThat(latest.path("entity_types").toString()).contains("\"code\":\"port\"").contains("\"name_en\":\"Port\"");
        assertThat(data(get("/internal/ontology/1"), serviceToken("basira-data"), "PUBLIC", null).path("version").asInt()).isEqualTo(1);
        call(get("/internal/ontology/latest"), cur1, null, 403);
    }

    // ------------------------------------------------------------------ 融合

    @Test
    void fusionLinksCorroboratesAndAlerts() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String rule = publishRule(rev1, token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of("type", "content", "name", "截获的船舶",
                "severity", "high", "conditions", List.of(Map.of("field", "source_type", "op", "eq", "value", "intercept"),
                        Map.of("field", "entity_type", "op", "in", "value", List.of("vessel")))));

        STUB.putAsset("AST-F1", "ORG-A", asset("intercept", "Intercept 1", 0), List.of(
                mention("m1", "Gulf Marine Co", "organization", Map.of()),
                mention("m2", "Sea Star", "vessel", Map.of("mmsi", "412-345-678"))),
                // a2 不符合本体（member_of 的主体须为 person）：跳过这一条，其余照常写入
                List.of(assertion("a1", "m2", "m1", "operated_by"), assertion("a2", "m2", "m1", "member_of")),
                List.of(segment("Gulf Marine Co operates the Sea Star")));
        int before = changesCalls();
        assertThat(machineStored("ORG-A", "AST-F1", "T1")).isTrue();
        assertThat(changesCalls()).isEqualTo(before + 1);
        // 重复投递：不再融合
        assertThat(machineStored("ORG-A", "AST-F1", "T1")).isFalse();
        assertThat(changesCalls()).isEqualTo(before + 1);

        Map<String, Object> vessel = orgEntity("ORG-A", "Sea Star");
        Map<String, Object> person = orgEntity("ORG-A", "Gulf Marine Co");
        // 识别码与公共实体一致 → 自动关联
        assertThat(vessel.get("public_entity_id")).isEqualTo("ENT-P1");
        Map<String, Object> rel = STUB.relations.values().stream().filter(r -> vessel.get("id").equals(r.get("source_entity_id")))
                .findFirst().orElseThrow();
        assertThat(rel.get("type")).isEqualTo("operated_by");
        assertThat(rel.get("target_entity_id")).isEqualTo(person.get("id"));
        String relId = (String) rel.get("id");
        assertThat(STUB.relations.values().stream().filter(r -> "member_of".equals(r.get("type")))).isEmpty();
        // 每个实体一条出处证据，指向提及所在的分段
        for (Map<String, Object> e : List.of(vessel, person)) {
            List<Map<String, Object>> ev = STUB.evidence.stream().filter(x -> e.get("id").equals(x.get("entity_id"))).toList();
            assertThat(ev).hasSize(1);
            assertThat(ev.get(0).get("asset_id")).isEqualTo("AST-F1");
            assertThat(ev.get(0).get("segment_id")).isNotNull();
            assertThat((String) ev.get(0).get("snippet")).contains("Sea Star");
        }
        JsonNode task = find(data(get("/tasks"), rev1, null), "asset_id", "AST-F1");
        assertThat(task.path("stats").path("skipped_relations").asInt()).isEqualTo(1);
        assertThat(task.path("stats").path("entity_evidence").asInt()).isEqualTo(2);

        // 单一信源族：最高 mid，这里只有一个证据 → weak
        String rev2 = token("A-REV2", "ORG-A", "REVIEWER");
        JsonNode cor = data(get("/corroborations/relation/" + relId), rev2, null);
        assertThat(cor.path("strength").asText()).isEqualTo("weak");
        assertThat(cor.path("missing_dimensions").toString()).contains("space", "behavior");

        // 告警：一条（主体为素材）
        JsonNode alerts = data(get("/alerts"), rev2, null);
        JsonNode alert = find(alerts, "rule_id", rule);
        assertThat(alert.path("severity").asText()).isEqualTo("high");
        assertThat(alert.path("subject").path("id").asText()).isEqualTo("AST-F1");
        assertThat(outbox("biz.alert.created")).isNotEmpty();

        // 第二份素材（另一个信源族）：识别码、名称与已有实体一致 → 关联；同一关系追加证据 → 重算强度
        STUB.putAsset("AST-F2", "ORG-A", asset("news", "News 1", 30), List.of(
                mention("m1", "Gulf Marine Co", "organization", Map.of()),
                mention("m2", "SEA STAR", "vessel", Map.of("mmsi", "412345678"))),
                List.of(assertion("a1", "m2", "m1", "operated_by")), List.of(segment("Gulf Marine Co and Sea Star")));
        int entities = STUB.entities.size();
        int relations = STUB.relations.size();
        assertThat(machineStored("ORG-A", "AST-F2", "T1")).isTrue();
        assertThat(STUB.entities.size()).isEqualTo(entities);
        assertThat(STUB.relations.size()).isEqualTo(relations);
        assertThat(STUB.evidence.stream().filter(e -> relId.equals(e.get("relation_id"))).count()).isEqualTo(2);
        cor = data(get("/corroborations/relation/" + relId), rev2, null);
        assertThat(cor.path("strength").asText()).isEqualTo("mid");
        assertThat(cor.path("history")).hasSize(1);
        // 强度经异步队列写回数据服务
        maintenance.outbound();
        assertThat(STUB.relations.get(relId).get("corroboration_strength")).isEqualTo("mid");
        // 第二份素材不是截获素材，不命中
        assertThat(count(data(get("/alerts"), rev2, null), "rule_id", rule)).isEqualTo(1);
        // 融合任务
        assertThat(data(get("/tasks"), rev2, null).toString()).contains("AST-F2").contains("SUCCEEDED");
        // 其他组织看不到
        assertThat(count(data(get("/alerts"), token("B-REV1", "ORG-B", "REVIEWER"), null), "rule_id", rule)).isZero();
        call(get("/corroborations/relation/" + relId), token("B-REV1", "ORG-B", "REVIEWER"), null, 404);

        // 图谱变化后重新印证（2.1）：融合写入、强度写回产生的变化不登记
        for (String reason : List.of(FusionService.REASON_PREFIX + "AST-F9", CorroborationTasks.STRENGTH_REASON)) {
            graphChanged("ORG-A", relId, reason);
        }
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_outbound WHERE kind = 'recorroborate' AND ref_id = ?",
                Integer.class, relId)).isZero();
        // 新闻素材的证据被作废（如说话人更正）→ 只剩一个信源族，回到 weak，并写回
        STUB.evidence.removeIf(e -> relId.equals(e.get("relation_id")) && "AST-F2".equals(e.get("asset_id")));
        graphChanged("ORG-A", relId, "证据作废");
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_outbound WHERE kind = 'recorroborate' AND ref_id = ?",
                Integer.class, relId)).isEqualTo(1);
        maintenance.outbound();
        maintenance.outbound();
        cor = data(get("/corroborations/relation/" + relId), rev2, null);
        assertThat(cor.path("strength").asText()).isEqualTo("weak");
        assertThat(cor.path("history")).hasSize(2);
        assertThat(STUB.relations.get(relId).get("corroboration_strength")).isEqualTo("weak");
    }

    private void graphChanged(String org, String relationId, String reason) throws Exception {
        String eid = "EVT-GC-" + IDS.incrementAndGet();
        assertThat(intake.handle(Map.of("event_id", eid, "org_id", org), event(eid, "data.graph.changed", "basira-data", org,
                Map.of("objects", List.of(Map.of("object_type", "relation", "object_id", relationId, "version", 3)),
                        "evidence_ids", List.of(), "reason", reason)))).isTrue();
    }

    @Test
    void assetsAreArchivedAndRestoredOnBehalfOfUser() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        JsonNode a = data(post("/assets/AST-ARC1:archive"), mem, Map.of("reason", "测试数据", "actor_id", "FAKE"));
        assertThat(a.path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(STUB.lastSpeakerCall).isEqualTo("POST /assets/AST-ARC1/archive");
        // 操作人由业务服务填写，不采信请求体
        assertThat(STUB.lastSpeakerBody).containsEntry("actor_id", "A-MEM").containsEntry("reason", "测试数据");
        call(post("/assets/AST-ARC1:archive"), mem, Map.of(), 400); // 原因必填
        data(post("/assets/AST-ARC1:restore"), mem, Map.of());
        assertThat(STUB.lastSpeakerCall).isEqualTo("POST /assets/AST-ARC1/restore");
        assertThat(STUB.lastSpeakerBody).containsEntry("actor_id", "A-MEM");
        // 没有工作台角色的账号不能归档
        call(post("/assets/AST-ARC1:archive"), token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of("reason", "x"), 403);
    }

    @Test
    void transcriptEditsAndManualGraphEvidenceAreWrittenOnBehalfOfUser() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        data(post("/assets/AST-TR1/transcript"), mem, Map.of("edits", List.of(Map.of("seq", 0, "text", "Viper, this is Falcon.")),
                "expected_version", 0, "reason", "呼号听错了", "actor_id", "FAKE"));
        assertThat(STUB.lastSpeakerCall).isEqualTo("POST /assets/AST-TR1/transcript");
        // 操作人由业务服务填写
        assertThat(STUB.lastSpeakerBody).containsEntry("actor_id", "A-MEM").containsEntry("expected_version", 0);
        call(post("/assets/AST-TR1/transcript"), mem, Map.of("edits", List.of()), 400);   // 原因必填
        call(post("/assets/AST-TR1/transcript"), token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of("reason", "x"), 403);

        // 工作台新增实体并挂上本素材的证据：证据为手工类别，来源类别由业务服务确定
        STUB.putAsset("AST-MAN1", "ORG-A", asset("audio", "radio", 0), List.of(), List.of(), List.of(segment("Falcon here")));
        int before = STUB.evidence.size();
        data(post("/graph/changes"), mem, Map.of("reason", "录音中提到", "entities", List.of(Map.of("ref", "n", "type", "person",
                "label", "Falcon", "origin", "MANUAL")), "evidence", List.of(Map.of("entity", Map.of("ref", "n"), "asset_id", "AST-MAN1",
                "source_family", "osint", "kind", "machine", "snippet", "Falcon here"))));
        Map<String, Object> ev = STUB.evidence.get(before);
        assertThat(ev).containsEntry("kind", "manual").containsEntry("asset_id", "AST-MAN1");
        assertThat(ev.get("source_family")).isNotEqualTo("osint").isNotNull();

        // 属性值（评审 R5-P04）：分析员提交的一律为人工录入，录入人为本人，不接受提及
        data(post("/graph/changes"), mem, Map.of("reason", "核对船旗", "property_values", List.of(Map.of("entity", Map.of("id", "ENT-X"),
                "property", "flag", "value", "CN", "kind", "extracted", "mention_id", "MEN-1", "reliability", "B"))));
        Map<String, Object> sent = STUB.changeBodies.get(STUB.changeBodies.size() - 1);
        assertThat(sent).containsEntry("asserted_by", "A-MEM");
        assertThat(sent.get("property_values").toString()).contains("kind=manual", "reliability=B").doesNotContain("MEN-1", "extracted");
    }

    @Test
    void fusionWritesMentionPropertiesAsExtractedValues() throws Exception {
        Map<String, Object> a = new java.util.HashMap<>(asset("news", "Flag story", 0));
        a.put("metadata", Map.of("source_reliability", "B"));
        Map<String, Object> m = new java.util.HashMap<>(mention("m1", "Iron Tide", "vessel", Map.of("mmsi", "273444555")));
        m.put("properties", Map.of("flag", "IR", "mmsi", "273444555"));
        STUB.putAsset("AST-PV1", "ORG-A", a, List.of(m), List.of(), List.of(segment("Iron Tide flies the Iranian flag")));
        machineStored("ORG-A", "AST-PV1", "T1");
        Map<String, Object> sent = STUB.changeBodies.stream().filter(b -> String.valueOf(b.get("reason")).contains("AST-PV1")).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pvs = (List<Map<String, Object>>) sent.get("property_values");
        assertThat(pvs).hasSize(1); // 识别码不重复写为属性
        assertThat(pvs.get(0)).containsEntry("property", "flag").containsEntry("value", "IR").containsEntry("kind", "extracted")
                .containsEntry("asset_id", "AST-PV1").containsEntry("mention_id", "m1").containsEntry("reliability", "B");
        assertThat(pvs.get(0).get("entity").toString()).contains("ref");
    }

    @Test
    void shortNamesInOneArticleJoinTheFullNameUnlessAmbiguousOrPlaces() throws Exception {
        STUB.putAsset("AST-SF1", "ORG-A", asset("news", "Short forms", 0), List.of(
                        mention("m1", "USS Hershel \"Woody\" Williams", "vessel", Map.of()),
                        mention("m2", "Williams", "vessel", Map.of()),
                        mention("m3", "John Williams", "person", Map.of()),
                        mention("m4", "Mary Williams", "person", Map.of()),
                        mention("m5", "Williams", "person", Map.of()),
                        mention("m6", "Havana, Cuba", "location", Map.of()),
                        mention("m7", "Cuba", "location", Map.of())),
                List.of(), List.of(segment("USS Hershel \"Woody\" Williams left Havana, Cuba. Williams sailed on; John Williams and Mary Williams "
                        + "spoke, Williams said. Cuba objected.")));
        machineStored("ORG-A", "AST-SF1", "T1");
        Map<String, Object> sent = STUB.changeBodies.stream().filter(b -> String.valueOf(b.get("reason")).contains("AST-SF1")).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> entities = (List<Map<String, Object>>) sent.get("entities");
        List<String> labels = entities.stream().map(e -> e.get("type") + ":" + e.get("label")).toList();
        // 船的简称并进全称；人名简称遇到两个同姓的人不合并；地点不做简称合并
        assertThat(labels).containsExactlyInAnyOrder("vessel:USS Hershel \"Woody\" Williams", "person:John Williams", "person:Mary Williams",
                "person:Williams", "location:Havana, Cuba", "location:Cuba");
    }

    @Test
    void speakerIdentityIsConfirmedByReviewersOnBehalfOfUser() throws Exception {
        STUB.putAsset("AST-SP1", "ORG-A", asset("news", "radio call", 0), List.of(), List.of(), List.of(segment("Viper here")));
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        data(post("/assets/AST-SP1/speakers/S2:confirm"), rev1, Map.of("entity_id", "ENT-V", "reason", "听过原声"));
        // 来源类别由业务服务按素材来源类型给出（与融合一致）
        assertThat(STUB.lastSpeakerBody.get("source_family")).isNotNull();
        assertThat(STUB.lastSpeakerCall).isEqualTo("PUT /assets/AST-SP1/speakers/S2/identity");
        // 操作人由业务服务填写，不采信请求体
        assertThat(STUB.lastSpeakerBody).containsEntry("actor_id", "A-REV1").containsEntry("entity_id", "ENT-V");
        data(post("/assets/AST-SP1/speakers/S2:unconfirm"), rev1, Map.of("reason", "认错了", "actor_id", "FAKE"));
        assertThat(STUB.lastSpeakerCall).isEqualTo("POST /assets/AST-SP1/speakers/S2/identity:revoke");
        assertThat(STUB.lastSpeakerBody).containsEntry("actor_id", "A-REV1");
        // 普通成员没有权限；原因必填；标签格式
        call(post("/assets/AST-SP1/speakers/S2:confirm"), token("A-MEM", "ORG-A", "MEMBER"), Map.of("entity_id", "ENT-V", "reason", "x"), 403);
        call(post("/assets/AST-SP1/speakers/S2:confirm"), rev1, Map.of("entity_id", "ENT-V"), 400);
        call(post("/assets/AST-SP1/speakers/S%20X:confirm"), rev1, Map.of("entity_id", "ENT-V", "reason", "x"), 400);
    }

    @Test
    void ambiguousNamesProduceMergeSuggestion() throws Exception {
        STUB.putEntity("ENT-O1", "ORG-A", "person", "Omar Haddad", Map.of());
        STUB.putEntity("ENT-O2", "ORG-A", "person", "Omar Haddad", Map.of());
        STUB.putAsset("AST-M1", "ORG-A", asset("news", "Omar", 0), List.of(mention("m1", "Omar Haddad", "person", Map.of())),
                List.of(), List.of(segment("Omar Haddad spoke")));
        machineStored("ORG-A", "AST-M1", "T1");
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        JsonNode s = find(data(get("/merge-suggestions"), rev1, null), "asset_id", "AST-M1");
        assertThat(s.path("kind").asText()).isEqualTo("MERGE");
        assertThat(s.path("candidate_ids").toString()).contains("ENT-O1", "ENT-O2");
        // 评审 Z47：之后同名的素材挂到等待消歧的实体上，不再新建实体、不再开新建议
        long omars = STUB.entities.values().stream().filter(e -> "Omar Haddad".equals(e.get("label"))).count();
        for (int k = 2; k <= 4; k++) {
            STUB.putAsset("AST-M" + k, "ORG-A", asset("news", "Omar " + k, 0), List.of(mention("m1", "Omar Haddad", "person", Map.of())),
                    List.of(), List.of(segment("Omar Haddad again")));
            machineStored("ORG-A", "AST-M" + k, "T1");
        }
        assertThat(STUB.entities.values().stream().filter(e -> "Omar Haddad".equals(e.get("label"))).count()).isEqualTo(omars);
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_merge_suggestion WHERE status = 'OPEN' AND reason::text LIKE '%omar%'",
                Integer.class)).isEqualTo(1);
        // 接受 → 实体合并审批 → 另一名审核员通过 → 异步合并
        JsonNode accepted = data(post("/merge-suggestions/" + s.path("id").asText() + ":accept"), rev1, Map.of("keep_id", "ENT-O1"));
        assertThat(accepted.path("status").asText()).isEqualTo("PENDING_APPROVAL");
        approveAs(token("A-REV2", "ORG-A", "REVIEWER"), "entity_merge", s.path("id").asText());
        maintenance.outbound();
        Map<String, Object> m = STUB.merges.stream().filter(x -> "ENT-O1".equals(x.get("keep"))).findFirst().orElseThrow();
        assertThat(m.get("merge_ids").toString()).contains("ENT-O2");
        assertThat(m.get("approval_id")).isNotNull();
        JsonNode done = data(get("/approvals/" + m.get("approval_id")), rev1, null);
        assertThat(done.path("effect_status").asText()).isEqualTo("DONE"); // 评审 Z26
    }

    /** 抽取的别名（doc/实体手工合并设计.md 第 9 节）：归到同一实体、写入别名；别名命中另一个已有实体时生成合并建议。 */
    @Test
    void statedAliasesLinkMentionsAndSuggestMerges() throws Exception {
        String rev1 = token("T-REV1", "ORG-T", "REVIEWER");
        // 1. 新实体带别名；后文单独出现的别名提及归到同一实体，关系挂在同一实体上
        Map<String, Object> ak = new LinkedHashMap<>(mention("al1", "Abu Rami Haddar", "person", Map.of()));
        ak.put("aliases", List.of("Rami Seif"));
        STUB.putAsset("AST-AL1", "ORG-T", asset("news", "Alias 1", 0), List.of(mention("al2", "Rami Seif", "person", Map.of()), ak,
                        mention("al3", "Northgate Holdings", "organization", Map.of())),
                List.of(assertion("AS-AL1", "al2", "al3", "communicates_with")),
                List.of(segment("Abu Rami Haddar, also known as Rami Seif, joined Northgate Holdings. Rami Seif runs its port office.")));
        machineStored("ORG-T", "AST-AL1", "T1");
        Map<String, Object> rami = orgEntity("ORG-T", "Abu Rami Haddar");
        assertThat((List<String>) rami.get("aliases")).containsExactly("Rami Seif");
        assertThat(STUB.entities.values().stream().filter(e -> "ORG-T".equals(e.get("org_id")) && "Rami Seif".equals(e.get("label")))).isEmpty();
        assertThat(STUB.relations.values().stream().filter(r -> rami.get("id").equals(r.get("source_entity_id"))
                && "communicates_with".equals(r.get("type")))).hasSize(1);
        // 2. 后来的素材只写别名：按名称对上同一实体
        STUB.putAsset("AST-AL2", "ORG-T", asset("news", "Alias 2", 0), List.of(mention("al4", "Rami Seif", "person", Map.of())),
                List.of(), List.of(segment("Rami Seif was seen in Port Sudan.")));
        machineStored("ORG-T", "AST-AL2", "T1");
        assertThat(STUB.entities.values().stream().filter(e -> "ORG-T".equals(e.get("org_id")) && "Rami Seif".equals(e.get("label")))).isEmpty();
        // 3. 名称没有命中、别名只命中一个已有实体：关联到它，本名加为别名
        STUB.putEntity("ENT-AL-H", "ORG-T", "person", "Hadi Qasem", Map.of());
        Map<String, Object> hq = new LinkedHashMap<>(mention("al5", "The Falcon", "person", Map.of()));
        hq.put("aliases", List.of("Hadi Qasem"));
        STUB.putAsset("AST-AL3", "ORG-T", asset("news", "Alias 3", 0), List.of(hq), List.of(),
                List.of(segment("The Falcon, whose real name is Hadi Qasem, left Aden.")));
        machineStored("ORG-T", "AST-AL3", "T1");
        assertThat((List<String>) STUB.entities.get("ENT-AL-H").get("aliases")).containsExactly("The Falcon");
        assertThat(STUB.entities.values().stream().filter(e -> "ORG-T".equals(e.get("org_id")) && "The Falcon".equals(e.get("label")))).isEmpty();
        // 4. 已有实体的别名命中另一个已有实体：补上别名，生成合并建议（依据带原文片段），不自动合并
        STUB.putEntity("ENT-AL-S", "ORG-T", "person", "Samir Daoud", Map.of());
        STUB.putEntity("ENT-AL-B", "ORG-T", "person", "Abu Yusuf", Map.of());
        Map<String, Object> sd = new LinkedHashMap<>(mention("al6", "Samir Daoud", "person", Map.of()));
        sd.put("aliases", List.of("Abu Yusuf"));
        STUB.putAsset("AST-AL4", "ORG-T", asset("news", "Alias 4", 0), List.of(sd), List.of(),
                List.of(segment("Samir Daoud, who uses the alias Abu Yusuf, crossed into Oman.")));
        machineStored("ORG-T", "AST-AL4", "T1");
        assertThat((List<String>) STUB.entities.get("ENT-AL-S").get("aliases")).containsExactly("Abu Yusuf");
        JsonNode s = find(data(get("/merge-suggestions"), rev1, null), "asset_id", "AST-AL4");
        assertThat(s.path("entity_id").asText()).isEqualTo("ENT-AL-S");
        assertThat(s.path("candidate_ids").toString()).contains("ENT-AL-B");
        assertThat(s.path("reason").path("alias_statement").path("snippet").asText()).contains("Abu Yusuf");
        assertThat(STUB.merges.stream().noneMatch(m -> "ENT-AL-S".equals(m.get("keep")))).isTrue();
        // 5. 识别码冲突的不算候选
        STUB.putEntity("ENT-AL-V1", "ORG-T", "vessel", "Sea Lark", Map.of("mmsi", "636000111"));
        STUB.putEntity("ENT-AL-V2", "ORG-T", "vessel", "Blue Lark", Map.of("mmsi", "636000222"));
        Map<String, Object> sl = new LinkedHashMap<>(mention("al7", "Sea Lark", "vessel", Map.of("mmsi", "636000111")));
        sl.put("aliases", List.of("Blue Lark"));
        STUB.putAsset("AST-AL5", "ORG-T", asset("news", "Alias 5", 0), List.of(sl), List.of(),
                List.of(segment("Sea Lark, formerly Blue Lark, left Jeddah.")));
        machineStored("ORG-T", "AST-AL5", "T1");
        assertThat(count(data(get("/merge-suggestions"), rev1, null), "asset_id", "AST-AL5")).isZero();
    }

    /** 可能同一目标（doc/实体手工合并设计.md 第 10 节）：融合后异步检查，按属性或关系重合生成合并建议。 */
    @Test
    void similarEntitiesProduceMergeSuggestions() throws Exception {
        String rev1 = token("T-REV1", "ORG-T", "REVIEWER");
        STUB.putEntity("ENT-SM1", "ORG-T", "person", "Tariq Mansour", Map.of());
        for (String id : List.of("ENT-SM2", "ENT-SM3", "ENT-SM4", "ENT-SM5", "ENT-SM6", "ENT-SM7")) {
            STUB.putEntity(id, "ORG-T", "person", "Sm " + id, Map.of());
        }
        STUB.similar.put("ENT-SM1", List.of(
                // 电话相同 → 算
                Map.of("entity_id", "ENT-SM2", "label", "T. Mansour", "shared_properties", Map.of("phone", "+97150 1234567"),
                        "shared_neighbors", List.of(), "shared_neighbor_count", 0, "neighbor_count", 4, "candidate_neighbor_count", 1,
                        "directly_related", false),
                // 共同相邻 3 个、重合度 3/(4+3-3)=0.75 → 算
                Map.of("entity_id", "ENT-SM3", "label", "Courier", "shared_properties", Map.of(),
                        "shared_neighbors", List.of("ENT-N1", "ENT-N2", "ENT-N3"), "shared_neighbor_count", 3, "neighbor_count", 4,
                        "candidate_neighbor_count", 3, "directly_related", false),
                // 只有出生日期相同 → 不算
                Map.of("entity_id", "ENT-SM4", "shared_properties", Map.of("date_of_birth", "1980-01-02"), "shared_neighbor_count", 0,
                        "neighbor_count", 4, "candidate_neighbor_count", 0, "directly_related", false),
                // 重合度够但直接相连 → 不算
                Map.of("entity_id", "ENT-SM5", "shared_properties", Map.of(), "shared_neighbors", List.of("ENT-N1", "ENT-N2", "ENT-N3"),
                        "shared_neighbor_count", 3, "neighbor_count", 4, "candidate_neighbor_count", 3, "directly_related", true),
                // 重合度 3/(4+10-3)≈0.27 → 不算
                Map.of("entity_id", "ENT-SM6", "shared_properties", Map.of(), "shared_neighbors", List.of("ENT-N1", "ENT-N2", "ENT-N3"),
                        "shared_neighbor_count", 3, "neighbor_count", 4, "candidate_neighbor_count", 10, "directly_related", false),
                // 反方向已有未处理的建议 → 不重复
                Map.of("entity_id", "ENT-SM7", "shared_properties", Map.of("email", "tm@example.org"), "shared_neighbor_count", 0,
                        "neighbor_count", 4, "candidate_neighbor_count", 0, "directly_related", false)));
        admin.update("""
                INSERT INTO biz_merge_suggestion (id, org_id, kind, entity_id, candidate_ids, reason, status, created_at, updated_at)
                VALUES ('MSG-SMREV', 'ORG-T', 'MERGE', 'ENT-SM7', ARRAY['ENT-SM1'], '{}', 'OPEN', now(), now())""");
        STUB.putAsset("AST-SM1", "ORG-T", asset("news", "Similar", 0), List.of(mention("sm1", "Tariq Mansour", "person", Map.of())),
                List.of(), List.of(segment("Tariq Mansour arrived in Muscat.")));
        machineStored("ORG-T", "AST-SM1", "T1");
        maintenance.outbound();
        assertThat(STUB.lastSimilarQuery.get("properties").toString()).contains("phone", "email", "website", "date_of_birth", "nationality");
        JsonNode s = find(data(get("/merge-suggestions"), rev1, null), "entity_id", "ENT-SM1");
        assertThat(s.path("candidate_ids")).extracting(JsonNode::asText).containsExactly("ENT-SM2", "ENT-SM3");
        assertThat(s.path("reason").path("reason").asText()).isEqualTo("可能为同一对象");
        assertThat(s.path("reason").path("similar").get(0).path("shared_properties").path("phone").asText()).isEqualTo("+97150 1234567");
        assertThat(s.path("reason").path("similar").get(1).path("overlap").asDouble()).isEqualTo(0.75);
        // 拒绝后再融合：不再提出
        data(post("/merge-suggestions/" + s.path("id").asText() + ":reject"), rev1, Map.of("reason", "不同的人"));
        STUB.putAsset("AST-SM2", "ORG-T", asset("news", "Similar 2", 0), List.of(mention("sm2", "Tariq Mansour", "person", Map.of())),
                List.of(), List.of(segment("Tariq Mansour left Muscat.")));
        machineStored("ORG-T", "AST-SM2", "T1");
        maintenance.outbound();
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_merge_suggestion WHERE entity_id = 'ENT-SM1' AND status = 'OPEN'",
                Integer.class)).isZero();
    }

    /** 人工合并（doc/实体手工合并设计.md）：同一人的两个化名，分析员发起合并，另一名审核员审批后合并。 */
    @Test
    void analystsMergeAliasesByHand() throws Exception {
        STUB.putEntity("ENT-AK1", "ORG-A", "person", "Abu Khalil", Map.of());
        STUB.putEntity("ENT-AK2", "ORG-A", "person", "Khalil Nasser", Map.of());
        STUB.putEntity("ENT-AK3", "ORG-A", "vessel", "Khalil Star", Map.of());
        STUB.putEntity("ENT-AK4", "ORG-A", "person", "Old Khalil", Map.of()).put("merged_into", "ENT-AK1");
        STUB.putEntity("ENT-AKB", "ORG-B", "person", "Khalil B", Map.of());
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String note = "两份报告的出生日期、住址和联系人一致，判断为同一人的化名";
        // 参数校验：依据为空、合并自己、类型不兼容、已合并、其他组织、不存在、超过 5 个
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1", "merge_ids", List.of("ENT-AK2")), 400);
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1", "merge_ids", List.of("ENT-AK1"), "reason", note), 400);
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1", "merge_ids", List.of("ENT-AK3"), "reason", note), 409);
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1", "merge_ids", List.of("ENT-AK4"), "reason", note), 409);
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1", "merge_ids", List.of("ENT-AKB"), "reason", note), 400);
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1", "merge_ids", List.of("ENT-NOPE"), "reason", note), 400);
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1",
                "merge_ids", List.of("ENT-X1", "ENT-X2", "ENT-X3", "ENT-X4", "ENT-X5", "ENT-X6"), "reason", note), 400);
        // 以前被拒绝过：允许再提，依据里记下旧建议
        admin.update("""
                INSERT INTO biz_merge_suggestion (id, org_id, kind, entity_id, candidate_ids, reason, status, created_at, updated_at)
                VALUES ('MSG-AKOLD', 'ORG-A', 'MERGE', 'ENT-AK2', ARRAY['ENT-AK1'], '{}', 'REJECTED', now(), now())""");
        JsonNode s = data(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK1", "merge_ids", List.of("ENT-AK2"), "reason", note));
        assertThat(s.path("status").asText()).isEqualTo("PENDING_APPROVAL");
        assertThat(s.path("kind").asText()).isEqualTo("MERGE");
        assertThat(s.path("reason").path("manual").asBoolean()).isTrue();
        assertThat(s.path("reason").path("note").asText()).isEqualTo(note);
        assertThat(s.path("reason").path("proposed_by").asText()).isEqualTo("A-REV1");
        assertThat(s.path("reason").path("previously_rejected").toString()).contains("MSG-AKOLD");
        // 已在未处理的建议里：不能重复提
        call(post("/merge-suggestions"), rev1, Map.of("keep_id", "ENT-AK2", "merge_ids", List.of("ENT-AK1"), "reason", note), 409);
        // 另一名审核员审批通过 → 异步合并
        approveAs(token("A-REV2", "ORG-A", "REVIEWER"), "entity_merge", s.path("id").asText());
        maintenance.outbound();
        Map<String, Object> m = STUB.merges.stream().filter(x -> "ENT-AK1".equals(x.get("keep"))).findFirst().orElseThrow();
        assertThat(m.get("merge_ids").toString()).contains("ENT-AK2");
        assertThat(m.get("approval_id")).isNotNull();
        assertThat(admin.queryForObject("SELECT status FROM biz_merge_suggestion WHERE id = ?", String.class, s.path("id").asText()))
                .isEqualTo("ACCEPTED");
    }

    /** 评审 Z26：审批通过后的动作有执行状态；失败时审批显示“执行失败”和原因，并通知提交人和审批人。 */
    @Test
    void approvedActionThatFailsIsReportedOnTheApproval() throws Exception {
        STUB.putEntity("ENT-EF1", "ORG-A", "person", "Effect Failer", Map.of());
        STUB.putEntity("ENT-EF2", "ORG-A", "person", "Effect Failer", Map.of());
        STUB.putAsset("AST-EF1", "ORG-A", asset("news", "Effect", 0), List.of(mention("m1", "Effect Failer", "person", Map.of())),
                List.of(), List.of(segment("Effect Failer spoke")));
        machineStored("ORG-A", "AST-EF1", "T1");
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String rev2 = token("A-REV2", "ORG-A", "REVIEWER");
        JsonNode s = find(data(get("/merge-suggestions"), rev1, null), "asset_id", "AST-EF1");
        data(post("/merge-suggestions/" + s.path("id").asText() + ":accept"), rev1, Map.of("keep_id", "ENT-EF1"));
        String approval = findTask(rev2, s.path("id").asText()).path("approval_id").asText();
        STUB.mergeConflictKeep = "ENT-EF1";
        try {
            approveAs(rev2, "entity_merge", s.path("id").asText());
            JsonNode a = data(get("/approvals/" + approval), rev1, null);
            assertThat(a.path("status").asText()).isEqualTo("APPROVED");
            assertThat(a.path("effect_status").asText()).isEqualTo("PENDING");
            maintenance.outbound();
            a = data(get("/approvals/" + approval), rev1, null);
            assertThat(a.path("effect_status").asText()).isEqualTo("FAILED");
            assertThat(a.path("effect_error").asText()).contains("DATA-CONFLICT-0001", "label");
            String ev = outbox("approval.effect-failed").stream().filter(x -> x.contains(approval)).findFirst().orElseThrow();
            assertThat(ev).contains("A-REV1", "A-REV2"); // 提交人和审批人
            // 合并建议退回待处理，可以按当前内容重新接受
            assertThat(admin.queryForObject("SELECT status FROM biz_merge_suggestion WHERE id = ?", String.class, s.path("id").asText()))
                    .isEqualTo("OPEN");
        } finally {
            STUB.mergeConflictKeep = null;
        }
    }

    /** 阶段 2（评审 Z49）：审核员拒绝过的合并候选，后续素材不再提出同样的建议。 */
    @Test
    void rejectedMergeCandidatesAreNotSuggestedAgain() throws Exception {
        STUB.putEntity("ENT-R1", "ORG-A", "vessel", "Twin One", Map.of("mmsi", "273111111"));
        STUB.putEntity("ENT-R2", "ORG-A", "vessel", "Twin Two", Map.of("imo", "9111111"));
        List<Map<String, Object>> both = List.of(mention("m1", "Twin", "vessel", Map.of("mmsi", "273111111", "imo", "9111111")));
        STUB.putAsset("AST-RJ1", "ORG-A", asset("news", "Twin 1", 0), both, List.of(), List.of(segment("Twin seen")));
        machineStored("ORG-A", "AST-RJ1", "T1");
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        JsonNode s = find(data(get("/merge-suggestions"), rev1, null), "asset_id", "AST-RJ1");
        assertThat(s.path("candidate_ids").toString()).contains("ENT-R2");
        data(post("/merge-suggestions/" + s.path("id").asText() + ":reject"), rev1, Map.of("reason", "两艘不同的船"));
        STUB.putAsset("AST-RJ2", "ORG-A", asset("news", "Twin 2", 0), both, List.of(), List.of(segment("Twin seen again")));
        machineStored("ORG-A", "AST-RJ2", "T1");
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_merge_suggestion WHERE asset_id = 'AST-RJ2'", Integer.class)).isZero();
    }

    @Test
    void deniedEntitiesAreNotRecreatedByLaterMaterial() throws Exception {
        STUB.putEntity("ENT-DN1", "ORG-A", "person", "Ghost Captain", Map.of());
        STUB.putEntity("ENT-DN2", "ORG-A", "vessel", "Phantom Hull", Map.of("mmsi", "273222333"));
        STUB.entities.get("ENT-DN1").put("state", "denied");
        STUB.entities.get("ENT-DN2").put("state", "denied");
        long before = STUB.entities.size();
        // 同名（无识别码）、同识别码（换了名字）的提及都不再新建实体，也不产生关系；无关的提及照常处理
        STUB.putAsset("AST-DN1", "ORG-A", asset("news", "Ghost again", 0),
                List.of(mention("m1", "Ghost Captain", "person", Map.of()), mention("m2", "Renamed Hull", "vessel", Map.of("mmsi", "273222333")),
                        mention("m3", "Real Harbour", "location", Map.of())),
                List.of(assertion("as1", "m1", "m3", "located_at")),
                List.of(segment("Ghost Captain and Renamed Hull at Real Harbour")));
        machineStored("ORG-A", "AST-DN1", "T1");
        assertThat(STUB.entities.size()).isEqualTo(before + 1);
        assertThat(STUB.entities.values().stream().filter(e -> "Real Harbour".equals(e.get("label"))).count()).isEqualTo(1);
        assertThat(admin.queryForObject("SELECT stats->>'suppressed_denied' FROM biz_fusion WHERE asset_id = 'AST-DN1'", String.class)).isEqualTo("2");
        assertThat(admin.queryForObject("SELECT stats->>'created_relations' FROM biz_fusion WHERE asset_id = 'AST-DN1'", String.class)).isEqualTo("0");
        // 同名但识别码不同：不是被否决的那个对象，照常新建
        STUB.putAsset("AST-DN2", "ORG-A", asset("news", "Other hull", 0),
                List.of(mention("m1", "Phantom Hull", "vessel", Map.of("mmsi", "273999888"))), List.of(), List.of(segment("Phantom Hull")));
        machineStored("ORG-A", "AST-DN2", "T1");
        assertThat(STUB.entities.size()).isEqualTo(before + 2);
        // 恢复为 active 后照常关联
        STUB.entities.get("ENT-DN1").put("state", "active");
        STUB.putAsset("AST-DN3", "ORG-A", asset("news", "Ghost back", 0),
                List.of(mention("m1", "Ghost Captain", "person", Map.of())), List.of(), List.of(segment("Ghost Captain")));
        machineStored("ORG-A", "AST-DN3", "T1");
        assertThat(STUB.entities.size()).isEqualTo(before + 2);
        assertThat(admin.queryForObject("SELECT stats->>'linked' FROM biz_fusion WHERE asset_id = 'AST-DN3'", String.class)).isEqualTo("1");
    }

    // ------------------------------------------------------------------ 公共素材与关注范围

    @Test
    void publicAssetAlertsOnlyWatchingOrgs() throws Exception {
        String b1 = token("B-REV1", "ORG-B", "REVIEWER");
        data(post("/watchlists"), b1, Map.of("name", "关注船舶", "items", List.of(Map.of("kind", "IDENTIFIER", "value", "mmsi:412 345 678"))));
        String rule = publishRule(b1, token("B-ADM", "ORG-B", "ORG_ADMIN"), Map.of("type", "content", "name", "关注对象出现",
                "severity", "medium", "conditions", List.of(Map.of("field", "watchlist_hit", "op", "eq", "value", true))));
        // 组织 C 有规则但没有关注范围；PUBLIC 素材不会在 C 执行
        STUB.putAsset("AST-P1", "PUBLIC", asset("ais", "AIS report", 0), List.of(mention("m1", "Sea Star", "vessel", Map.of("mmsi", "412345678"))),
                List.of(), List.of(segment("Sea Star position report")));
        assertThat(machineStored("PUBLIC", "AST-P1", "T1")).isTrue();
        Map<String, Object> f = admin.queryForMap("SELECT stats::text AS s FROM biz_fusion WHERE asset_id = 'AST-P1'");
        assertThat((String) f.get("s")).contains("ORG-B").doesNotContain("ORG-A");
        JsonNode alert = find(data(get("/alerts"), b1, null), "rule_id", rule);
        assertThat(alert.path("subject").path("id").asText()).isEqualTo("AST-P1");
        assertThat(data(get("/alerts"), token("A-REV1", "ORG-A", "REVIEWER"), null).toString()).doesNotContain("AST-P1");
        // 告警属于组织 B
        assertThat(admin.queryForObject("SELECT org_id FROM biz_alert WHERE rule_id = ?", String.class, rule)).isEqualTo("ORG-B");
        // 公共素材链接到公共实体，不新建
        assertThat(STUB.entities.values().stream().filter(e -> "PUBLIC".equals(e.get("org_id"))).count()).isEqualTo(1);
    }

    @Test
    void disabledOrgsAreNoLongerFused() throws Exception {
        String d1 = token("D-REV1", "ORG-D", "REVIEWER");
        data(post("/watchlists"), d1, Map.of("name", "关注船舶", "items", List.of(Map.of("kind", "IDENTIFIER", "value", "mmsi:412 999 001"))));
        STUB.putAsset("AST-D0", "PUBLIC", asset("ais", "AIS before", 0), List.of(mention("m1", "Sea Owl", "vessel", Map.of("mmsi", "412999001"))),
                List.of(), List.of(segment("Sea Owl position")));
        assertThat(machineStored("PUBLIC", "AST-D0", "T1")).isTrue();
        assertThat(admin.queryForObject("SELECT stats::text FROM biz_fusion WHERE asset_id = 'AST-D0'", String.class)).contains("ORG-D");

        String eid = "EVT-" + IDS.incrementAndGet();
        assertThat(intake.handle(Map.of("event_id", eid, "org_id", "PLATFORM"), event(eid, "iam.org.disabled", "basira-iam", "PLATFORM",
                Map.of("org_id", "ORG-D")))).isTrue();
        // 伪造的停用事件被拒绝
        String bad = "EVT-" + IDS.incrementAndGet();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> intake.handle(Map.of("event_id", bad, "org_id", "PLATFORM"),
                event(bad, "iam.org.disabled", "basira-source", "PLATFORM", Map.of("org_id", "ORG-B")))).isInstanceOf(IllegalArgumentException.class);

        // 停用后：公共素材不再分发给 D；D 自己的素材不再融合
        STUB.putAsset("AST-D1", "PUBLIC", asset("ais", "AIS after", 0), List.of(mention("m1", "Sea Owl", "vessel", Map.of("mmsi", "412999001"))),
                List.of(), List.of(segment("Sea Owl position again")));
        assertThat(machineStored("PUBLIC", "AST-D1", "T1")).isTrue();
        assertThat(admin.queryForObject("SELECT stats::text FROM biz_fusion WHERE asset_id = 'AST-D1'", String.class)).doesNotContain("ORG-D");
        STUB.putAsset("AST-D2", "ORG-D", asset("upload", "Memo", 0), List.of(), List.of(), List.of(segment("memo")));
        assertThat(machineStored("ORG-D", "AST-D2", "T1")).isFalse();
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_fusion WHERE asset_id = 'AST-D2'", Integer.class)).isZero();
    }

    // ------------------------------------------------------------------ 告警处置

    @Test
    void alertLifecycleDedupAndSla() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String rule = publishRule(rev1, token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of("type", "content", "name", "导弹关键词",
                "severity", "critical", "suppression_minutes", 60,
                "conditions", List.of(Map.of("field", "text", "op", "regex", "value", "missile\\s+launch"))));
        STUB.putAsset("AST-L1", "ORG-A", asset("news", "Report", 0), List.of(), List.of(), List.of(segment("Possible MISSILE  launch observed")));
        machineStored("ORG-A", "AST-L1", "T1");
        JsonNode alert = find(data(get("/alerts"), mem, null), "rule_id", rule);
        String id = alert.path("id").asText();
        // 同一素材重新处理（新任务）→ 合并到已有告警
        machineStored("ORG-A", "AST-L1", "T2");
        assertThat(data(get("/alerts/" + id), mem, null).path("hit_count").asInt()).isEqualTo(2);
        assertThat(count(data(get("/alerts"), mem, null), "rule_id", rule)).isEqualTo(1);

        // 时限：critical 15 分钟
        CLOCK.set(Instant.now().plus(Duration.ofMinutes(16)));
        assertThat(maintenance.slaBreaches()).isGreaterThanOrEqualTo(1);
        assertThat(outbox("biz.alert.sla-breached").toString()).contains(id);
        CLOCK.set(null);

        call(post("/alerts/" + id + ":acknowledge"), mem, Map.of(), 400); // 必须填写原因
        data(post("/alerts/" + id + ":acknowledge"), mem, Map.of("reason", "我来处理"));
        call(post("/alerts/" + id + ":confirm"), mem, Map.of("reason", "x"), 409); // 状态不对
        data(post("/alerts/" + id + ":investigate"), mem, Map.of("reason", "核查"));
        call(post("/alerts/" + id + ":false_positive"), mem, Map.of("reason", "误报"), 403); // critical 只有审核员能判定
        int critBefore = data(get("/overview"), rev1, null).path("alerts_open").path("critical").asInt();
        data(post("/alerts/" + id + ":false_positive"), rev1, Map.of("reason", "新闻稿中的历史事件"));
        // 态势总览的级别计数与告警流同口径：判为误报的不再计入
        assertThat(data(get("/overview"), rev1, null).path("alerts_open").path("critical").asInt()).isEqualTo(critBefore - 1);
        // 判为误报后再次命中：新建告警，不被已有结论的告警吸收（评审 Z57）
        machineStored("ORG-A", "AST-L1", "T2b");
        assertThat(data(get("/alerts/" + id), mem, null).path("hit_count").asInt()).isEqualTo(2);
        String again = admin.queryForObject("SELECT id FROM biz_alert WHERE rule_id = ? AND id <> ?", String.class, rule, id);
        assertThat(outbox("biz.alert.created").toString()).contains(again);
        admin.update("DELETE FROM biz_alert_hit WHERE alert_id = ?", again);
        admin.update("DELETE FROM biz_alert WHERE id = ?", again);
        call(post("/alerts/" + id + ":close"), mem, Map.of("reason", "关闭"), 403);
        JsonNode closed = data(post("/alerts/" + id + ":close"), rev1, Map.of("reason", "关闭"));
        assertThat(closed.path("status").asText()).isEqualTo("CLOSED");
        assertThat(closed.path("history")).hasSize(4);
        assertThat(closed.path("assignee_id").asText()).isEqualTo("A-MEM");
        assertThat(data(get("/alert-rules/" + rule), rev1, null).path("false_positive_count").asInt()).isEqualTo(1);
        // 关闭后在抑制时间内再次命中：不产生新告警
        machineStored("ORG-A", "AST-L1", "T3");
        assertThat(count(data(get("/alerts"), mem, null), "rule_id", rule)).isEqualTo(1);
    }

    /**
     * 航迹参与交叉印证（doc/航迹参与交叉印证设计.md 第 4、7 章）：
     * 船舶关闭 AIS 的情报 + MMSI 对应、正在靠近情报地点、出现对应特征的航迹 → 两个信源族，空间、行为满分，可到 strong；
     * 只有"附近有航迹"（一个锚点）不计分，列为弱关联候选；先有情报后有航迹时由航迹侧触发重新印证；关系层级不变。
     */
    @Test
    void tracksCorroborateRelationsWithTwoAnchors() throws Exception {
        String mem = token("T-MEM", "ORG-T", "MEMBER");
        STUB.putEntity("ENT-T1", "ORG-T", "vessel", "Coral Dawn", Map.of("mmsi", "563000111"));
        STUB.putEntity("ENT-T2", "ORG-T", "location", "Ras al Hadd", Map.of())
                .put("geo", Map.of("lat", 22.53, "lng", 59.8, "precision_km", 1.0, "source", "gazetteer"));
        STUB.putEntity("ENT-T3", "ORG-T", "organization", "Halvard Shipping", Map.of());
        STUB.relations.put("REL-T1", new LinkedHashMap<>(Map.of("id", "REL-T1", "org_id", "ORG-T", "source_entity_id", "ENT-T1",
                "target_entity_id", "ENT-T2", "type", "located_at", "tier", "CANDIDATE", "state", "system_discovered", "version", 1)));
        STUB.relations.put("REL-T2", new LinkedHashMap<>(Map.of("id", "REL-T2", "org_id", "ORG-T", "source_entity_id", "ENT-T3",
                "target_entity_id", "ENT-T2", "type", "located_at", "tier", "CANDIDATE", "state", "system_discovered", "version", 1)));
        STUB.evidence.add(new LinkedHashMap<>(Map.of("id", "EVD-T1", "relation_id", "REL-T1", "asset_id", "AST-T1", "source_family", "osint",
                "captured_at", "2026-12-28T10:00:00Z", "snippet", "The vessel switched off its AIS near Ras al Hadd",
                "method_tags", List.of("ais_dark"))));
        STUB.evidence.add(new LinkedHashMap<>(Map.of("id", "EVD-T2", "relation_id", "REL-T2", "asset_id", "AST-T2", "source_family", "osint",
                "captured_at", "2026-12-28T10:00:00Z", "snippet", "aircraft flew low into Ras al Hadd", "method_tags", List.of("low_level_entry"))));
        java.util.function.Function<String, com.basira.biz.corroboration.Corroborator.Result> corroborate =
                id -> orgScopeForTest.call("ORG-T", () -> corroborator.relation(id));

        // 1. 先有情报、还没有航迹：空间、行为缺失，弱；记下关注点。Coral Dawn 有 MMSI，只记航迹键，不按地点找别的船
        assertThat(corroborate.apply("REL-T1").strength()).isEqualTo("weak");
        assertThat(admin.queryForList("SELECT kind FROM biz_corroboration_watch WHERE relation_id = 'REL-T1' ORDER BY kind", String.class))
                .containsExactly("track");

        // 2. 航迹到了：从南面向北驶近 Ras al Hadd，期间关闭 AIS（特征）。航迹侧触发登记重新印证，15 分钟内不重复触发
        STUB.trackPoints.put("563000111", List.of(
                Map.of("ts", "2026-12-28T08:00:00Z", "lat", 21.9, "lng", 59.8, "speed_kt", 12.0, "heading_deg", 2.0),
                Map.of("ts", "2026-12-28T09:00:00Z", "lat", 22.1, "lng", 59.8, "speed_kt", 12.0, "heading_deg", 1.0),
                Map.of("ts", "2026-12-28T09:05:00Z", "lat", 35.0, "lng", 40.0, "speed_kt", 12.0),
                Map.of("ts", "2026-12-28T10:30:00Z", "lat", 22.5, "lng", 59.81, "speed_kt", 11.0, "heading_deg", 0.0)));
        admin.update("""
                INSERT INTO biz_track_feature (track_key, track_kind, feature, from_ts, to_ts, min_lat, max_lat, min_lng, max_lng)
                VALUES ('563000111', 'VESSEL', 'ais_dark', '2026-12-28T09:10:00Z', '2026-12-28T10:20:00Z', 22.1, 22.5, 59.8, 59.81)""");
        List<com.basira.biz.track.TrackFeatureStore.Hit> hits = List.of(new com.basira.biz.track.TrackFeatureStore.Hit("ais_dark",
                Instant.parse("2026-12-28T10:20:00Z"), Map.of(), 22.5, 59.81));
        admin.update("DELETE FROM biz_outbound WHERE kind IN ('recorroborate', 'corroboration-segment')");
        assertThat(corroborationWatch.onFeatures("563000111", hits)).isEqualTo(1);
        assertThat(corroborationWatch.onFeatures("563000111", hits)).isZero();
        assertThat(admin.queryForObject("SELECT payload->>'relation_ids' FROM biz_outbound WHERE kind = 'recorroborate' AND org_id = 'ORG-T'",
                String.class)).contains("REL-T1").doesNotContain("REL-T2");
        maintenance.outbound();

        // 3. 身份（MMSI）+ 空间（2.4 公里，正在靠近）+ 行为（ais_dark）：两个信源族，空间、行为满分 → strong；跳点不当作最近点
        JsonNode cor = data(get("/corroborations/relation/REL-T1"), mem, null);
        assertThat(cor.path("strength").asText()).isEqualTo("strong");
        assertThat(cor.path("dimensions").path("independence").path("note").asText()).contains("air_picture");
        assertThat(cor.path("dimensions").path("space").path("score").asDouble()).isEqualTo(1.0);
        assertThat(cor.path("dimensions").path("behavior").path("score").asDouble()).isEqualTo(1.0);
        assertThat(cor.path("missing_dimensions")).extracting(JsonNode::asText).doesNotContain("space", "behavior");
        JsonNode t = cor.path("tracks").get(0);
        assertThat(t.path("track_key").asText()).isEqualTo("563000111");
        assertThat(t.path("counted").asBoolean()).isTrue();
        assertThat(t.path("anchors")).extracting(JsonNode::asText).containsExactly("identity", "space", "behavior");
        assertThat(t.path("closest_km").asDouble()).isBetween(2.0, 4.5);
        assertThat(t.path("approaching").asBoolean()).isTrue();
        assertThat(t.path("methods")).extracting(JsonNode::asText).containsExactly("ais_dark");
        assertThat(t.path("note").asText()).contains("Ras al Hadd", "正在靠近", "AIS 中断", "身份（识别码）", "情报早于航迹");
        assertThat(cor.path("narrative").asText()).contains("航迹 563000111");
        // 航迹段登记保留；关系层级不变
        maintenance.outbound();
        assertThat(STUB.segments).anySatisfy(sg -> assertThat(sg).containsEntry("ref_type", "corroboration")
                .containsEntry("track_key", "563000111").containsEntry("ref_id", cor.path("id").asText()));
        assertThat(STUB.relations.get("REL-T1").get("tier")).isEqualTo("CANDIDATE");
        // 融合研判：范围内关系的印证计入的航迹自动带入（来源"印证"），印证记录带航迹说明
        JsonNode fs = data(post("/fusion/sessions"), mem, Map.of("title", "Coral Dawn", "seed", Map.of("entity_ids", List.of("ENT-T2"))));
        JsonNode sc = data(post("/fusion/sessions/" + fs.path("id").asText() + "/scope"), mem, null);
        JsonNode ft = find(sc.path("tracks"), "track_key", "563000111");
        assertThat(ft.path("source").asText()).isEqualTo("corroboration");
        assertThat(ft.path("relation_id").asText()).isEqualTo("REL-T1");
        assertThat(ft.path("segment").path("from").asText()).isNotEmpty();
        assertThat(sc.path("corroborations").path("REL-T1").path("tracks").get(0).path("note").asText()).contains("Ras al Hadd");

        // 实体坐标或识别码变了（事件中带 corroboration_inputs）：该实体的关系重新印证；其他实体变化不触发
        admin.update("DELETE FROM biz_outbound WHERE kind = 'recorroborate'");
        for (Map<String, Object> obj : List.of(Map.<String, Object>of("object_type", "entity", "object_id", "ENT-T3", "version", 2),
                Map.<String, Object>of("object_type", "entity", "object_id", "ENT-T2", "version", 2, "corroboration_inputs", true))) {
            String eid = "EVT-GC-" + IDS.incrementAndGet();
            assertThat(intake.handle(Map.of("event_id", eid, "org_id", "ORG-T"), event(eid, "data.graph.changed", "basira-data", "ORG-T",
                    Map.of("objects", List.of(obj), "evidence_ids", List.of(), "reason", "manual edit")))).isTrue();
        }
        assertThat(admin.queryForList("SELECT payload->>'entity_ids' FROM biz_outbound WHERE kind = 'recorroborate' AND org_id = 'ORG-T'",
                String.class)).containsExactly("[\"ENT-T2\"]");
        assertThat(orgScopeForTest.call("ORG-T", () -> com.basira.biz.corroboration.CorroborationTasks.relationsOf(data, "ENT-T2")))
                .containsExactlyInAnyOrder("REL-T1", "REL-T2");
        maintenance.outbound();
        assertThat(admin.queryForObject("SELECT status FROM biz_outbound WHERE kind = 'recorroborate' AND org_id = 'ORG-T'", String.class))
                .isEqualTo("DONE");

        // 4. 没有行为特征时只有身份 + 空间：仍计入，行为 0 → mid（weak → mid）
        admin.update("DELETE FROM biz_track_feature WHERE track_key = '563000111'");
        assertThat(corroborate.apply("REL-T1").strength()).isEqualTo("mid");

        // 5. 地点附近有航迹，但没有情报手法对应的特征（只有绕圈）：不作候选
        STUB.trackPoints.put("abc123", List.of(
                Map.of("ts", "2026-12-28T09:00:00Z", "lat", 22.3, "lng", 59.6, "altitude_ft", 2500, "speed_kt", 160.0),
                Map.of("ts", "2026-12-28T09:05:00Z", "lat", 22.5, "lng", 59.75, "altitude_ft", 2000, "speed_kt", 160.0)));
        admin.update("""
                INSERT INTO biz_track_feature (track_key, track_kind, feature, from_ts, to_ts, min_lat, max_lat, min_lng, max_lng)
                VALUES ('abc123', 'AIR', 'loiter', '2026-12-28T09:00:00Z', '2026-12-28T09:05:00Z', 22.3, 22.5, 59.6, 59.75)""");
        com.basira.biz.corroboration.Corroborator.Result r2 = corroborate.apply("REL-T2");
        assertThat(r2.strength()).isEqualTo("weak");
        assertThat(data(get("/corroborations/relation/REL-T2"), mem, null).path("tracks")).isEmpty();

        // 6. 有对应特征（低空）、但在 60 公里外：关系有坐标地点时，特征要在地点附近才算行为锚点；没有锚点，不列出
        STUB.trackPoints.put("def456", List.of(
                Map.of("ts", "2026-12-28T09:30:00Z", "lat", 21.9, "lng", 59.9, "altitude_ft", 2000, "speed_kt", 180.0),
                Map.of("ts", "2026-12-28T09:35:00Z", "lat", 21.99, "lng", 59.95, "altitude_ft", 1800, "speed_kt", 180.0)));
        admin.update("""
                INSERT INTO biz_track_feature (track_key, track_kind, feature, from_ts, to_ts, min_lat, max_lat, min_lng, max_lng)
                VALUES ('def456', 'AIR', 'low_altitude', '2026-12-28T09:30:00Z', '2026-12-28T09:35:00Z', 21.9, 21.99, 59.9, 59.95)""");
        r2 = corroborate.apply("REL-T2");
        assertThat(r2.strength()).isEqualTo("weak");
        assertThat(r2.missing()).contains("space", "behavior");
        assertThat(data(get("/corroborations/relation/REL-T2"), mem, null).path("tracks")).isEmpty();

        // 7. 身份对上了，但航迹和特征都在 70 多公里外（2026-12-30 评估：情报说在富查伊拉绕圈，航迹在迪拜以南绕圈）：
        // 只有身份一个锚点，列为弱关联候选、不计分，说明里写明特征不在相关地点附近
        STUB.trackPoints.put("563000111", List.of(
                Map.of("ts", "2026-12-28T09:00:00Z", "lat", 23.1, "lng", 59.8, "speed_kt", 12.0, "heading_deg", 90.0),
                Map.of("ts", "2026-12-28T10:00:00Z", "lat", 23.2, "lng", 59.9, "speed_kt", 12.0, "heading_deg", 90.0)));
        admin.update("""
                INSERT INTO biz_track_feature (track_key, track_kind, feature, from_ts, to_ts, min_lat, max_lat, min_lng, max_lng)
                VALUES ('563000111', 'VESSEL', 'ais_dark', '2026-12-28T09:10:00Z', '2026-12-28T09:50:00Z', 23.1, 23.2, 59.8, 59.9)""");
        // 同时有一条不相干的船就在 Ras al Hadd 关闭 AIS：关系一端（Coral Dawn）有 MMSI，按地点找到的别的船不作候选
        STUB.trackPoints.put("563000999", List.of(
                Map.of("ts", "2026-12-28T09:30:00Z", "lat", 22.52, "lng", 59.79, "speed_kt", 10.0, "heading_deg", 0.0),
                Map.of("ts", "2026-12-28T09:40:00Z", "lat", 22.53, "lng", 59.8, "speed_kt", 10.0, "heading_deg", 0.0)));
        admin.update("""
                INSERT INTO biz_track_feature (track_key, track_kind, feature, from_ts, to_ts, min_lat, max_lat, min_lng, max_lng)
                VALUES ('563000999', 'VESSEL', 'ais_dark', '2026-12-28T09:30:00Z', '2026-12-28T09:40:00Z', 22.52, 22.53, 59.79, 59.8)""");
        assertThat(corroborate.apply("REL-T1").strength()).isEqualTo("weak");
        JsonNode c1 = data(get("/corroborations/relation/REL-T1"), mem, null);
        assertThat(c1.path("tracks").toString()).doesNotContain("563000999");
        JsonNode far = find(c1.path("tracks"), "track_key", "563000111");
        assertThat(far.path("counted").asBoolean()).isFalse();
        assertThat(far.path("anchors")).extracting(JsonNode::asText).containsExactly("identity");
        assertThat(far.path("methods")).isEmpty();
        assertThat(far.path("note").asText()).contains("不在相关地点附近", "弱关联候选");
    }

    /** 风险分制（doc/风险分制设计.md）：命中规则的权重累加；公共素材在没有关注它的组织中只打分；规则停用后重新计算。 */
    @Test
    void fusionSessionsScopeBriefAndSimilarAssessments() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String bob = token("A-BOB", "ORG-A", "MEMBER");
        String other = token("B-MEM", "ORG-B", "MEMBER");
        STUB.putEntity("ENT-F1", "ORG-A", "vessel", "Sea Wolf", Map.of());
        STUB.putEntity("ENT-F2", "ORG-A", "location", "Bandar Abbas", Map.of());
        STUB.putEntity("ENT-F3", "ORG-A", "organization", "Gulf Lines", Map.of());
        Map<String, Object> rel1 = new LinkedHashMap<>(Map.of("id", "REL-F1", "org_id", "ORG-A", "source_entity_id", "ENT-F1",
                "target_entity_id", "ENT-F2", "type", "located_at", "tier", "CANDIDATE", "state", "system_discovered", "version", 1));
        STUB.relations.put("REL-F1", rel1);
        STUB.relations.put("REL-F2", new LinkedHashMap<>(Map.of("id", "REL-F2", "org_id", "ORG-A", "source_entity_id", "ENT-F3",
                "target_entity_id", "ENT-F2", "type", "operates_in", "tier", "CANDIDATE", "state", "system_discovered", "version", 1)));
        STUB.putAsset("AST-F1", "ORG-A", Map.of("title", "Sea Wolf at Bandar Abbas", "captured_at", "2026-12-20T08:00:00Z"),
                List.of(), List.of(), List.of());
        STUB.evidence.add(new LinkedHashMap<>(Map.of("id", "EVD-F1", "relation_id", "REL-F1", "asset_id", "AST-F1",
                "source_family", "osint", "captured_at", "2026-12-20T08:00:00Z", "snippet", "Sea Wolf docked")));
        admin.update("DELETE FROM biz_corroboration WHERE object_id = 'REL-F1'");
        admin.update("""
                INSERT INTO biz_corroboration (id, org_id, object_type, object_id, ruleset_version, strength, weighted_score, dimensions,
                  missing_dimensions, suggested_credibility, evidence_ids, version, updated_at)
                VALUES ('COR-F1', 'ORG-A', 'relation', 'REL-F1', 1, 'mid', 0.62, '{"time": {"score": 1}}', '{space}', '3', '{EVD-F1}', 1, now())""");

        // 从素材新建：素材证据关联的关系和两端实体作为种子
        call(post("/fusion/sessions"), mem, Map.of("seed", Map.of()), 400);
        JsonNode s = data(post("/fusion/sessions"), mem, Map.of("title", "Sea Wolf", "seed", Map.of("asset_ids", List.of("AST-F1"))));
        String id = s.path("id").asText();
        assertThat(s.path("scope").path("seed_entity_ids")).extracting(JsonNode::asText).containsExactly("ENT-F1", "ENT-F2");
        assertThat(s.path("scope").path("seed_relation_ids")).extracting(JsonNode::asText).containsExactly("REL-F1");
        assertThat(s.path("scope").path("depth").asInt()).isEqualTo(1);
        assertThat(s.path("editable").asBoolean()).isTrue();

        // 本组织可见、只有创建人能改；其他组织看不到
        assertThat(find(data(get("/fusion/sessions"), bob, null), "id", id).path("editable").asBoolean()).isFalse();
        assertThat(data(get("/fusion/sessions").param("mine", "true"), bob, null).findValuesAsText("id")).doesNotContain(id);
        assertThat(data(get("/fusion/sessions"), other, null).findValuesAsText("id")).doesNotContain(id);
        call(get("/fusion/sessions/" + id), other, null, 404);
        call(put("/fusion/sessions/" + id), bob, Map.of("expected_version", 1, "notes", "x"), 403);

        // 范围聚合：子图、证据、印证
        JsonNode scope = data(post("/fusion/sessions/" + id + "/scope"), bob, null);
        assertThat(scope.path("edges").findValuesAsText("id")).containsExactlyInAnyOrder("REL-F1", "REL-F2");
        assertThat(scope.path("nodes").findValuesAsText("id")).contains("ENT-F1", "ENT-F2", "ENT-F3");
        assertThat(scope.path("evidence").path("REL-F1").path("items").get(0).path("snippet").asText()).isEqualTo("Sea Wolf docked");
        assertThat(STUB.lastEvidenceQuery.get("per_object")).isEqualTo(3);
        assertThat(scope.path("corroborations").path("REL-F1").path("strength").asText()).isEqualTo("mid");
        assertThat(scope.path("changes")).isEmpty();

        // 钉选（乐观锁），钉选对象的版本变化
        JsonNode u = data(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 1, "notes", "check registry",
                "pinned", List.of(Map.of("type", "relation", "id", "REL-F1", "version", 1), Map.of("type", "entity", "id", "ENT-F1", "version", 1))));
        assertThat(u.path("version").asInt()).isEqualTo(2);
        assertThat(u.path("pinned")).hasSize(2);
        call(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 1, "notes", "y"), 409);
        call(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 2, "pinned", List.of(Map.of("type", "asset", "id", "AST-F1"))), 400);
        rel1.put("version", 2);
        JsonNode changes = data(post("/fusion/sessions/" + id + "/scope"), mem, null).path("changes");
        assertThat(changes).hasSize(1);
        assertThat(changes.get(0).path("id").asText()).isEqualTo("REL-F1");
        assertThat(changes.get(0).path("to_version").asInt()).isEqualTo(2);

        // 疑似重复：依据与钉选重叠至少一半的未终结结论
        STUB.assessments.put("ASM-F1", new LinkedHashMap<>(Map.of("id", "ASM-F1", "org_id", "ORG-A", "title", "Sea Wolf in port",
                "state", "pending_confirmation", "version", 1, "basis", List.of(Map.of("type", "relation", "id", "REL-F1")))));
        STUB.assessments.put("ASM-F2", new LinkedHashMap<>(Map.of("id", "ASM-F2", "org_id", "ORG-A", "title", "Unrelated",
                "state", "verified", "version", 1, "basis", List.of(Map.of("type", "relation", "id", "REL-F1"),
                        Map.of("type", "entity", "id", "ENT-F1"), Map.of("type", "entity", "id", "ENT-F3")))));
        JsonNode similar = data(get("/fusion/sessions/" + id + "/similar-assessments"), mem, null);
        assertThat(similar).extracting(x -> x.path("id").asText()).containsExactly("ASM-F2", "ASM-F1");
        assertThat(similar.get(0).path("overlap").asDouble()).isEqualTo(1.0);
        assertThat(similar.get(1).path("overlap").asDouble()).isEqualTo(0.5);
        assertThat(STUB.lastAssessmentQuery.get("states")).contains("pending_confirmation", "verified");
        call(get("/fusion/sessions/" + id + "/similar-assessments").param("basis", "asset:AST-F1"), mem, null, 400);

        // AI 研判：种子实体为焦点、钉选对象标记、附上印证记录；done 后记入会话的研判历史（本组织其他成员也能看到）
        STUB.modelCalls.clear();
        var r = httpPost("/fusion/sessions/" + id + "/brief", bob, "{\"language\":\"en\"}");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("event:done");
        assertThat(STUB.modelCalls.get(0)[0]).isEqualTo("POST /model/v1/brief");
        assertThat(STUB.modelCalls.get(0)[1]).isEqualTo("Bearer " + bob);
        JsonNode req = json.readTree(STUB.modelCalls.get(0)[2]);
        assertThat(req.path("session_id").asText()).isEqualTo(id);
        assertThat(req.path("objects")).extracting(o -> o.path("id").asText()).containsExactly("ENT-F1", "ENT-F2", "ENT-F3", "REL-F1", "REL-F2");
        assertThat(req.path("objects").get(0).path("focus").asBoolean()).isTrue();
        assertThat(req.path("objects").get(3).path("pinned").asBoolean()).isTrue();
        assertThat(req.path("corroborations").get(0).path("relation_id").asText()).isEqualTo("REL-F1");
        JsonNode briefs = data(get("/fusion/sessions/" + id + "/briefs"), mem, null);
        assertThat(briefs).hasSize(1);
        assertThat(briefs.get(0).path("account_id").asText()).isEqualTo("A-BOB");
        assertThat(briefs.get(0).path("result").path("sections").path("bluf").asText()).isEqualTo("Bottom line [S1].");
        assertThat(briefs.get(0).path("object_count").asInt()).isEqualTo(5);
        assertThat(httpPost("/fusion/sessions/" + id + "/brief", bob, "{\"mode\":\"followup\"}").statusCode()).isEqualTo(400);

        // 记下写出的结论；归档后不能再改
        assertThat(data(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 2, "add_assessment_id", "ASM-F9"))
                .path("assessment_ids")).extracting(JsonNode::asText).containsExactly("ASM-F9");
        call(post("/fusion/sessions/" + id + ":archive"), bob, null, 403);
        assertThat(data(post("/fusion/sessions/" + id + ":archive"), mem, null).path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(data(get("/fusion/sessions").param("status", "ARCHIVED"), mem, null).findValuesAsText("id")).contains(id);
        call(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 4, "notes", "z"), 409);
    }

    @Test
    void fusionSessionsCarryTracksResolveEntitiesAndSummariseTracksForTheBrief() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        STUB.putEntity("ENT-T1", "ORG-A", "vessel", "Blue Heron", Map.of("mmsi", "273111222"));
        STUB.putEntity("ENT-T2", "ORG-A", "location", "Tartus", Map.of());
        STUB.putEntity("ENT-T3", "ORG-A", "aircraft", "Cargo jet", Map.of("icao24", "4B1805"));
        STUB.relations.put("REL-T1", new LinkedHashMap<>(Map.of("id", "REL-T1", "org_id", "ORG-A", "source_entity_id", "ENT-T1",
                "target_entity_id", "ENT-T2", "type", "located_at", "tier", "CANDIDATE", "state", "system_discovered", "version", 1)));
        STUB.relations.put("REL-T2", new LinkedHashMap<>(Map.of("id", "REL-T2", "org_id", "ORG-A", "source_entity_id", "ENT-T3",
                "target_entity_id", "ENT-T2", "type", "located_at", "tier", "CANDIDATE", "state", "system_discovered", "version", 1)));
        String from = "2026-12-27T00:00:00Z", to = "2026-12-28T12:00:00Z";
        STUB.trackPoints.put("273111222", List.of(
                Map.of("ts", "2026-12-27T01:00:00Z", "lat", 34.9, "lng", 35.8, "speed_kt", 11.0, "callsign", "BLUE HERON"),
                Map.of("ts", "2026-12-28T06:00:00Z", "lat", 34.89, "lng", 35.87, "speed_kt", 0.4, "callsign", "BLUE HERON")));
        STUB.trackPoints.put("aa00bb", List.of(Map.of("ts", "2026-12-27T10:00:00Z", "lat", 33.0, "lng", 34.0, "altitude_ft", 31000)));

        // 时间窗不合法：超过 72 小时、结束早于开始
        call(post("/fusion/sessions"), mem, Map.of("seed", Map.of("tracks", List.of(Map.of("track_key", "aa00bb", "kind", "AIR")),
                "window", Map.of("from", "2026-12-20T00:00:00Z", "to", to))), 400);
        call(post("/fusion/sessions"), mem, Map.of("seed", Map.of("tracks", List.of(Map.of("track_key", "a/b", "kind", "AIR")))), 400);
        // 只有航迹（告警入口）：航迹按 MMSI 找到实体，作为种子；找不到实体的航迹也保留
        JsonNode s = data(post("/fusion/sessions"), mem, Map.of("title", "track alert", "seed", Map.of(
                "tracks", List.of(Map.of("track_key", "273111222", "kind", "VESSEL", "label", "BLUE HERON"),
                        Map.of("track_key", "AA00BB", "kind", "AIR", "label", "UNKNOWN")),
                "window", Map.of("from", from, "to", to))));
        String id = s.path("id").asText();
        assertThat(s.path("scope").path("seed_entity_ids")).extracting(JsonNode::asText).containsExactly("ENT-T1");
        assertThat(s.path("scope").path("tracks").get(1).path("track_key").asText()).isEqualTo("aa00bb");
        assertThat(s.path("scope").path("window").path("from").asText()).isEqualTo(from);

        // 范围：显式航迹（带实体）+ 平台实体对应的航迹（ICAO24 转为小写）
        JsonNode scope = data(post("/fusion/sessions/" + id + "/scope"), mem, null);
        JsonNode tracks = scope.path("tracks");
        assertThat(tracks).extracting(t -> t.path("track_key").asText()).containsExactly("273111222", "aa00bb");
        assertThat(tracks.get(0).path("entity_id").asText()).isEqualTo("ENT-T1");
        assertThat(tracks.get(0).path("source").asText()).isEqualTo("scope");
        // 加深一层后，经 Tartus 带出的飞机也有航迹
        data(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 1, "scope", Map.of("seed_entity_ids", List.of("ENT-T1", "ENT-T2"))));
        tracks = data(post("/fusion/sessions/" + id + "/scope"), mem, null).path("tracks");
        assertThat(tracks).extracting(t -> t.path("track_key").asText()).containsExactly("273111222", "aa00bb", "4b1805");
        assertThat(tracks.get(2).path("source").asText()).isEqualTo("entity");
        assertThat(tracks.get(2).path("kind").asText()).isEqualTo("AIR");

        // AI 研判：航迹摘要随请求送出，按 24 小时分段读取航迹点
        STUB.modelCalls.clear();
        STUB.trackPointCalls.clear();
        var r = httpPost("/fusion/sessions/" + id + "/brief", mem, "{\"language\":\"en\"}");
        assertThat(r.statusCode()).isEqualTo(200);
        JsonNode req = json.readTree(STUB.modelCalls.get(0)[2]);
        JsonNode t0 = req.path("tracks").get(0);
        assertThat(t0.path("id").asText()).isEqualTo("273111222");
        assertThat(t0.path("entity_id").asText()).isEqualTo("ENT-T1");
        assertThat(t0.path("summary").path("points").asInt()).isEqualTo(2);
        assertThat(t0.path("summary").path("callsigns")).extracting(JsonNode::asText).containsExactly("BLUE HERON");
        assertThat(t0.path("summary").path("speed_kt_max").asDouble()).isEqualTo(11.0);
        assertThat(req.path("tracks").get(1).path("summary").path("altitude_ft_max").asInt()).isEqualTo(31000);
        assertThat(STUB.trackPointCalls.stream().filter(c -> c.startsWith("273111222 "))).hasSize(2);
        assertThat(data(get("/fusion/sessions/" + id + "/briefs"), mem, null).get(0).path("object_count").asInt())
                .isEqualTo(req.path("objects").size() + 3);

        // 去掉所有种子、只留航迹仍可；两者都没有时不行
        data(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 2, "scope", Map.of("seed_entity_ids", List.of())));
        assertThat(data(post("/fusion/sessions/" + id + "/scope"), mem, null).path("nodes")).isEmpty();
        call(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 3, "scope", Map.of("tracks", List.of())), 400);
        // 清除时间窗
        JsonNode u = data(put("/fusion/sessions/" + id), mem, Map.of("expected_version", 3, "scope", java.util.Collections.singletonMap("window", null)));
        assertThat(u.path("scope").has("window")).isFalse();
    }

    @Test
    void factCheckScoresClaimsAgainstOtherOutletsByRule() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        java.util.function.BiFunction<String, String, Map<String, Object>> news = (title, src) -> {
            Map<String, Object> m = new LinkedHashMap<>(asset("news", title, 30));
            m.put("source_id", src);
            return m;
        };
        STUB.putAsset("AST-FC1", "PUBLIC", news.apply("Ship hit in strait", "NEWS-A"), List.of(), List.of(),
                List.of(segment("A ship was hit in the strait; two crew died.")));
        STUB.putAsset("AST-FC0", "PUBLIC", news.apply("Lonely story", "NEWS-A"), List.of(), List.of(), List.of(segment("Nothing else.")));
        String[][] reps = {{"AST-FCR1", "NEWS-B", "80"}, {"AST-FCR2", "NEWS-A", "90"}, {"AST-FCR3", "NEWS-C", "60"}, {"AST-FCR4", "NEWS-B", "70"}};
        List<Map<String, Object>> reports = new ArrayList<>();
        for (String[] r : reps) {
            STUB.putAsset(r[0], "PUBLIC", news.apply("Report " + r[0], r[1]), List.of(), List.of(), List.of(segment("Text of " + r[0])));
            reports.add(Map.of("id", r[0], "title", "Report " + r[0], "source_type", "news", "source_id", r[1],
                    "captured_at", Instant.now().toString(), "score", Integer.parseInt(r[2]), "shared_entities", List.of()));
        }
        STUB.sameEventReports.put("AST-FC1", reports);
        STUB.sameEvents.put("AST-FC1", 3);
        // 对照材料：每个其他平台得分最高的一篇（R1、R3），再补同平台和其余（R2、R4）
        STUB.factClaims = List.of(
                Map.of("claim", "一艘船在海峡被击中", "supported_by", List.of("S1", "S2"), "contradicted_by", List.of()),
                Map.of("claim", "船上有船员", "supported_by", List.of("S3"), "contradicted_by", List.of()),
                Map.of("claim", "两名船员死亡", "supported_by", List.of("S4"), "contradicted_by", List.of("S2"), "note", "S2 称无人死亡"));
        assertThat(data(get("/assets/AST-FC1/fact-check"), mem, null).isNull()).isTrue();
        int before = STUB.modelCalls.size();
        JsonNode r = data(post("/assets/AST-FC1/fact-check"), mem, Map.of("target", "zh"));
        // 100（两家其他媒体印证）、50（只有同一家媒体的其他报道：不算独立印证）、40（有争议）→ 平均 63，中可信
        assertThat(r.path("score").asInt()).isEqualTo(63);
        assertThat(r.path("verdict").asText()).isEqualTo("medium");
        assertThat(r.path("claims").findValuesAsText("status")).containsExactly("corroborated", "unverified", "disputed");
        assertThat(r.path("claims").get(0).path("platforms").asInt()).isEqualTo(2);
        assertThat(r.path("claims").get(0).path("supported_by").get(0).path("asset_id").asText()).isEqualTo("AST-FCR1");
        assertThat(r.path("claims").get(2).path("contradicted_by").get(0).path("asset_id").asText()).isEqualTo("AST-FCR3");
        assertThat(r.path("sources").findValuesAsText("asset_id")).containsExactly("AST-FCR1", "AST-FCR3", "AST-FCR2", "AST-FCR4");
        assertThat(r.path("sources").get(2).path("same_platform").asBoolean()).isTrue();
        assertThat(r.path("checked_by").asText()).isEqualTo("A-MEM");
        assertThat(STUB.modelCalls).hasSize(before + 1);
        String[] call = STUB.modelCalls.get(STUB.modelCalls.size() - 1);
        assertThat(call[0]).isEqualTo("POST /model/v1/fact-check");
        assertThat(call[1]).isEqualTo("Bearer " + mem);
        assertThat(call[2]).contains("two crew died").contains("\"ref\":\"S4\"").contains("Text of AST-FCR4").contains("\"outlet\":\"NEWS-A\"");
        // 读数据以用户本人的令牌转发
        assertThat(STUB.userDataCalls).contains("GET /assets/AST-FC1/same-event ORG-A", "GET /assets/AST-FCR3/segments ORG-A");
        // 最近一次的结果按组织保存
        assertThat(data(get("/assets/AST-FC1/fact-check"), mem, null).path("id").asText()).isEqualTo(r.path("id").asText());
        assertThat(data(get("/assets/AST-FC1/fact-check"), token("B-MEM", "ORG-B", "MEMBER"), null).isNull()).isTrue();
        // 没有其他报道：不调用模型，不保存
        JsonNode lone = data(post("/assets/AST-FC0/fact-check"), mem, Map.of());
        assertThat(lone.path("verdict").asText()).isEqualTo("unverified");
        assertThat(lone.path("reason").asText()).isEqualTo("no_reports");
        assertThat(STUB.modelCalls).hasSize(before + 1);
        assertThat(data(get("/assets/AST-FC0/fact-check"), mem, null).isNull()).isTrue();
        // 模型不可用：原样返回错误码，不保存
        STUB.factClaims = null;
        assertThat(call(post("/assets/AST-FC1/fact-check"), mem, Map.of(), 503).path("code").asText()).isEqualTo("ME-UNAVAIL-0001");
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_fact_check WHERE asset_id = 'AST-FC1'", Integer.class)).isEqualTo(1);
        call(post("/assets/AST-FC1/fact-check"), mem, Map.of("target", "<x>"), 400);
        call(post("/assets/AST-NONE/fact-check"), mem, Map.of(), 404);
    }

    @Test
    void platformCountComesFromSameEventReports() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String adm = token("A-ADM", "ORG-A", "ORG_ADMIN");
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String rule = publishRule(rev1, adm, Map.of("type", "content", "name", "多平台同报 A", "severity", "medium", "risk_weight", 25,
                "conditions", List.of(Map.of("field", "platform_count", "op", "gt", "value", 2),
                        Map.of("field", "text", "op", "contains", "value", "platform-probe"))));
        STUB.putAsset("AST-PLAT1", "ORG-A", asset("news", "One outlet", 0), List.of(), List.of(), List.of(segment("platform-probe one")));
        STUB.putAsset("AST-PLAT3", "ORG-A", asset("news", "Three outlets", 0), List.of(), List.of(), List.of(segment("platform-probe three")));
        STUB.sameEvents.put("AST-PLAT3", 3);
        machineStored("ORG-A", "AST-PLAT1", "T1");
        machineStored("ORG-A", "AST-PLAT3", "T1");
        String alerts = data(get("/alerts"), mem, null).toString();
        assertThat(count(data(get("/alerts?asset_id=AST-PLAT3"), mem, null), "rule_id", rule)).isEqualTo(1);
        assertThat(count(data(get("/alerts?asset_id=AST-PLAT1"), mem, null), "rule_id", rule)).isZero();
        assertThat(alerts).contains("Three outlets");
        assertThat(data(get("/risk?asset_ids=AST-PLAT3"), mem, null).get(0).path("score").asInt()).isEqualTo(25);
        assertThat(STUB.calls.toString()).contains("GET /assets/AST-PLAT3/same-event ORG-A");
    }

    @Test
    void contentRulesWithRiskWeightScoreAssets() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String adm = token("A-ADM", "ORG-A", "ORG_ADMIN");
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        // 权重只用于内容规则，范围 0–100
        call(post("/alert-rules"), rev1, Map.of("type", "geofence", "name", "x", "severity", "low", "risk_weight", 10,
                "conditions", List.of(Map.of("field", "altitude_ft", "op", "gt", "value", 1))), 400);
        call(post("/alert-rules"), rev1, Map.of("type", "content", "name", "x", "severity", "low", "risk_weight", 101,
                "conditions", List.of(Map.of("field", "text", "op", "contains", "value", "x"))), 400);
        String r1 = publishRule(rev1, adm, Map.of("type", "content", "name", "风险词 A", "severity", "medium", "risk_weight", 40.0,
                "threshold", 5, "conditions", List.of(Map.of("field", "text", "op", "contains", "value", "risk-probe-alpha"))));
        String r2 = publishRule(rev1, adm, Map.of("type", "content", "name", "风险词 B", "severity", "low", "risk_weight", 30,
                "match", "any", "conditions", List.of(Map.of("field", "text", "op", "contains", "value", "risk-probe-beta"),
                        Map.of("field", "text", "op", "contains", "value", "risk-probe-never"))));
        assertThat(admin.queryForObject("SELECT definition->>'risk_weight' FROM biz_alert_rule WHERE id = ?", String.class, r1))
                .isEqualTo("40");
        STUB.putAsset("AST-RISK1", "ORG-A", asset("news", "Risky report", 0), List.of(), List.of(),
                List.of(segment("risk-probe-alpha and risk-probe-beta together")));
        STUB.putAsset("AST-RISK2", "ORG-A", asset("news", "Calm report", 0), List.of(), List.of(), List.of(segment("nothing here")));
        machineStored("ORG-A", "AST-RISK1", "T1");
        machineStored("ORG-A", "AST-RISK2", "T1");

        JsonNode scores = data(get("/risk?asset_ids=AST-RISK1,AST-RISK2"), mem, null);
        assertThat(scores).hasSize(1);
        JsonNode s1 = scores.get(0);
        assertThat(s1.path("asset_id").asText()).isEqualTo("AST-RISK1");
        assertThat(s1.path("score").asInt()).isEqualTo(70);
        assertThat(s1.path("level").asText()).isEqualTo("high");
        assertThat(s1.path("title").asText()).isEqualTo("Risky report");
        assertThat(s1.path("source_type").asText()).isEqualTo("news");
        JsonNode b = find(s1.path("rules"), "rule_id", r2);
        assertThat(b.path("weight").asInt()).isEqualTo(30);
        assertThat(b.path("conditions").get(0).path("passed").asBoolean()).isTrue();
        assertThat(b.path("conditions").get(1).path("passed").asBoolean()).isFalse();
        // 风险分与告警的阈值无关：r1 阈值 5，还没有告警，但已计分
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_alert WHERE rule_id = ?", Integer.class, r1)).isZero();
        assertThat(data(get("/alerts?asset_id=AST-RISK1"), mem, null).toString()).contains(r2).doesNotContain(r1);

        JsonNode queue = data(get("/risk/assets?source_type=news&level=high&hours=" + 24 * 30), mem, null);
        assertThat(queue.toString()).contains("AST-RISK1");
        assertThat(data(get("/risk/assets?level=critical&hours=" + 24 * 30), mem, null).toString()).doesNotContain("AST-RISK1");
        JsonNode summary = data(get("/risk/summary?source_type=news&hours=" + 24 * 30), mem, null);
        assertThat(summary.path("levels").path("high").asInt()).isGreaterThanOrEqualTo(1);
        assertThat(summary.path("top_rules").toString()).contains("风险词 A");
        assertThat(summary.path("weighted_rules").asInt()).isGreaterThanOrEqualTo(2);
        // 其他组织看不到
        assertThat(data(get("/risk?asset_ids=AST-RISK1"), token("B-MEM", "ORG-B", "MEMBER"), null)).isEmpty();

        // 公共素材：ORG-A 没有关注它，也打分，但不告警
        STUB.putAsset("AST-RISKP", "PUBLIC", asset("news", "Public risky", 0), List.of(), List.of(),
                List.of(segment("public risk-probe-alpha")));
        machineStored("PUBLIC", "AST-RISKP", "T1");
        assertThat(data(get("/risk?asset_ids=AST-RISKP"), mem, null).get(0).path("score").asInt()).isEqualTo(40);
        assertThat(data(get("/alerts?asset_id=AST-RISKP"), mem, null)).isEmpty();

        // 停用 r1 后按现在的规则重新计算（规则变化事件）
        data(post("/alert-rules/" + r1 + ":disable"), rev1, Map.of());
        String eid = "EVT-" + IDS.incrementAndGet();
        intake.handle(Map.of("event_id", eid, "org_id", "ORG-A"), event(eid, "biz.alert-rule.changed", "basira-biz", "ORG-A",
                Map.of("rule_id", r1)));
        JsonNode after = data(get("/risk?asset_ids=AST-RISK1,AST-RISKP"), mem, null);
        assertThat(after).hasSize(1);
        assertThat(after.get(0).path("score").asInt()).isEqualTo(30);
        assertThat(after.get(0).path("level").asText()).isEqualTo("medium");
        data(post("/alert-rules/" + r2 + ":disable"), rev1, Map.of());
        orgScopeForTest.run("ORG-A", () -> riskScorer.rescore());
        assertThat(data(get("/risk?asset_ids=AST-RISK1"), mem, null)).isEmpty();
    }

    /** 第 2 批实测第 29 项（R6-P08）：同一主体的两条命中并发到达，不能产生两条同指纹的未结束告警。 */
    @Test
    void concurrentHitsOnTheSameSubjectMakeOneAlert() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String rule = publishRule(rev1, token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of("type", "content", "name", "并发命中",
                "severity", "low", "conditions", List.of(Map.of("field", "text", "op", "contains", "value", "race-probe"))));
        com.basira.biz.alert.AlertRuleService.Rule r = orgScopeForTest.call("ORG-A",
                () -> alertRules.published("content").stream().filter(x -> x.id().equals(rule)).findFirst().orElseThrow());
        for (int round = 0; round < 10; round++) {
            String subject = "asset:AST-RACE-" + round;
            java.util.concurrent.CyclicBarrier barrier = new java.util.concurrent.CyclicBarrier(2);
            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            List<java.util.concurrent.Future<?>> fs = new ArrayList<>();
            for (int k = 0; k < 2; k++) {
                fs.add(pool.submit(() -> {
                    barrier.await();
                    return orgScopeForTest.call("ORG-A", () -> txForTest.execute(st -> alertService.hit(r, subject,
                            Map.of("type", "asset", "id", subject), "并发", Map.of(), Instant.now())));
                }));
            }
            for (java.util.concurrent.Future<?> f : fs) {
                f.get(30, java.util.concurrent.TimeUnit.SECONDS);
            }
            pool.shutdown();
        }
        assertThat(admin.queryForObject("""
                SELECT count(*) FROM (SELECT fingerprint FROM biz_alert WHERE rule_id = ? GROUP BY 1 HAVING count(*) > 1) t""",
                Integer.class, rule)).isZero();
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_alert WHERE rule_id = ?", Integer.class, rule)).isEqualTo(10);
    }

    /** 评审 Z54：内容规则线上按窗口和阈值计数，与试运行的结果一致。 */
    @Test
    void contentRulesHonourWindowAndThresholdLikeTheDryRun() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        Map<String, Object> def = Map.of("type", "content", "name", "两次才告警", "severity", "low",
                "window_minutes", 30, "threshold", 2,
                "conditions", List.of(Map.of("field", "text", "op", "contains", "value", "window-probe")));
        String rule = publishRule(rev1, token("A-ADM", "ORG-A", "ORG_ADMIN"), def);
        STUB.putAsset("AST-W1", "ORG-A", asset("news", "Report", 0), List.of(), List.of(), List.of(segment("window-probe one")));
        STUB.putAsset("AST-W2", "ORG-A", asset("news", "Report", 0), List.of(), List.of(), List.of(segment("window-probe two")));
        machineStored("ORG-A", "AST-W1", "T1");
        machineStored("ORG-A", "AST-W2", "T1");
        // 每个主体只命中一次：未达到阈值，不告警（原来命中即告警）
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_alert WHERE rule_id = ?", Integer.class, rule)).isZero();
        // 同一主体窗口内第二次命中：告警
        machineStored("ORG-A", "AST-W1", "T2");
        assertThat(admin.queryForList("SELECT subject->>'id' FROM biz_alert WHERE rule_id = ?", String.class, rule))
                .containsExactly("AST-W1");
        // 试运行用同一段计算，结果与线上一致
        JsonNode dry = data(post("/alert-rules:dry-run"), rev1, def);
        assertThat(dry.path("matched").asLong()).isEqualTo(3);
        assertThat(dry.path("alerts").asLong()).isEqualTo(1);
        assertThat(dry.path("samples").get(0).path("subject_key").asText()).isEqualTo("asset:AST-W1");
    }

    /** 评审 Z51、Z52（系统内部分）：时限按状态计算并重复提醒；升级要有接手对象并通知；状态变化带原处理人。 */
    @Test
    void alertDeadlinesFollowStatusAndEscalationHasTarget() throws Exception {
        // 令牌按真实时间签发：处置操作用真实时钟，只在超时扫描时把时钟前移
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String rule = publishRule(rev1, token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of("type", "content", "name", "时限按状态",
                "severity", "high", "conditions", List.of(Map.of("field", "text", "op", "contains", "value", "sla-stage-probe"))));
        STUB.putAsset("AST-SLA1", "ORG-A", asset("news", "Report", 0), List.of(), List.of(), List.of(segment("sla-stage-probe text")));
        machineStored("ORG-A", "AST-SLA1", "T1");
        String id = find(data(get("/alerts"), mem, null), "rule_id", rule).path("id").asText();
        assertThat(admin.queryForObject("SELECT sla_stage FROM biz_alert WHERE id = ?", String.class, id)).isEqualTo("ACK");

        // 认领后进入“等待处置”，时限 high = 480 分钟；认领前的时限作废
        Instant t0 = Instant.now();
        data(post("/alerts/" + id + ":acknowledge"), mem, Map.of("reason", "我来处理"));
        JsonNode a = data(get("/alerts/" + id), mem, null);
        assertThat(a.path("sla_stage").asText()).isEqualTo("HANDLE");
        Instant due = Instant.parse(a.path("sla_due_at").asText());
        assertThat(due).isBetween(t0.plus(Duration.ofMinutes(480)), t0.plus(Duration.ofMinutes(481)));
        sweepAt(t0.plus(Duration.ofMinutes(100)));
        assertThat(outbox("biz.alert.sla-breached").toString()).doesNotContain(id);
        // 开始调查沿用认领时的时限
        data(post("/alerts/" + id + ":investigate"), mem, Map.of("reason", "核查"));
        assertThat(Instant.parse(data(get("/alerts/" + id), mem, null).path("sla_due_at").asText())).isEqualTo(due);

        // 超时：提醒，之后每 30 分钟（high 的认领时限）重复，共 3 次，最后一次标记 final
        sweepAt(due.plusSeconds(60));
        sweepAt(due.plusSeconds(60));   // 同一时刻不重复
        sweepAt(due.plus(Duration.ofMinutes(32)));
        sweepAt(due.plus(Duration.ofMinutes(63)));
        sweepAt(due.plus(Duration.ofMinutes(120)));
        List<String> sla = outbox("biz.alert.sla-breached").stream().filter(x -> x.contains(id)).toList();
        assertThat(sla).hasSize(3);
        assertThat(sla.get(0)).contains("\"stage\": \"HANDLE\"", "\"assignee_id\": \"A-MEM\"", "\"final\": false");
        assertThat(sla.get(2)).contains("\"final\": true");

        // 升级：升级对象必须持有接手权限（组织管理员默认没有）；默认升级给审核员
        call(post("/alerts/" + id + ":escalate"), mem, Map.of("reason", "需要审核员判断", "escalate_to", "ORG_ADMIN"), 400);
        call(post("/alerts/" + id + ":escalate"), mem, Map.of("reason", "需要审核员判断", "escalate_to", "MEMBER"), 400);
        Instant t1 = Instant.now();
        a = data(post("/alerts/" + id + ":escalate"), mem, Map.of("reason", "需要审核员判断"));
        assertThat(a.path("status").asText()).isEqualTo("ESCALATED");
        assertThat(a.path("escalated_to").asText()).isEqualTo("REVIEWER");
        assertThat(a.path("sla_stage").asText()).isEqualTo("ESCALATED");
        Instant escDue = Instant.parse(a.path("sla_due_at").asText());
        assertThat(escDue).isBetween(t1.plus(Duration.ofMinutes(30)), t1.plus(Duration.ofMinutes(31)));
        String esc = outbox("biz.alert.status-changed").stream().filter(x -> x.contains(id) && x.contains("\"to\": \"ESCALATED\""))
                .findFirst().orElseThrow();
        assertThat(esc).contains("\"escalated_to\": \"REVIEWER\"", "\"actor_id\": \"A-MEM\"", "\"level\": \"high\"");
        // 升级后的告警也计时
        sweepAt(escDue.plusSeconds(60));
        sla = outbox("biz.alert.sla-breached").stream().filter(x -> x.contains(id)).toList();
        assertThat(sla).hasSize(4);
        assertThat(sla.get(3)).contains("\"stage\": \"ESCALATED\"", "\"escalated_to\": \"REVIEWER\"");

        // 审核员接手：成为处理人，状态变化带原处理人（通知服务据此通知被接手的人）
        a = data(post("/alerts/" + id + ":investigate"), rev1, Map.of("reason", "接手"));
        assertThat(a.path("assignee_id").asText()).isEqualTo("A-REV1");
        assertThat(a.path("sla_stage").asText()).isEqualTo("HANDLE");
        String took = outbox("biz.alert.status-changed").stream().filter(x -> x.contains(id) && x.contains("\"from\": \"ESCALATED\""))
                .findFirst().orElseThrow();
        assertThat(took).contains("\"previous_assignee_id\": \"A-MEM\"", "\"assignee_id\": \"A-REV1\"");
        data(post("/alerts/" + id + ":confirm"), rev1, Map.of("reason", "属实"));
        assertThat(admin.queryForObject("SELECT sla_next_at IS NULL FROM biz_alert WHERE id = ?", Boolean.class, id)).isTrue();
    }

    private void sweepAt(Instant at) {
        CLOCK.set(at);
        try {
            maintenance.slaBreaches();
        } finally {
            CLOCK.set(null);
        }
    }

    // ------------------------------------------------------------------ 航迹规则

    @Test
    void trackRulesAlertRuleOwnersOnly() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String geo = publishRule(rev1, token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of("type", "geofence", "name", "机场附近高速",
                "severity", "high", "window_minutes", 5, "threshold", 2, "conditions", List.of(
                        Map.of("field", "position", "op", "within_km", "value", Map.of("lat", 25.2532, "lng", 55.3654), "radius_km", 100),
                        Map.of("field", "ground_speed_kt", "op", "gt", "value", 250))));
        String b1 = token("B-REV1", "ORG-B", "REVIEWER");
        String squawk = publishRule(b1, token("B-ADM", "ORG-B", "ORG_ADMIN"), Map.of("type", "track_anomaly", "name", "紧急代码",
                "severity", "critical", "conditions", List.of(Map.of("field", "squawk", "op", "eq", "value", "7700"))));
        Instant t0 = Instant.parse("2026-12-01T10:00:00Z");
        // 只有一个点满足 → 未达到阈值
        track("TRK1", List.of(point(t0, 25.3, 55.4, 300, null), point(t0.plusSeconds(10), 30.0, 60.0, 300, null)));
        assertThat(count(data(get("/alerts"), rev1, null), "rule_id", geo)).isZero();
        // 窗口内第二个点 → 告警
        track("TRK1", List.of(point(t0.plusSeconds(20), 25.31, 55.41, 320, null)));
        JsonNode a = find(data(get("/alerts"), rev1, null), "rule_id", geo);
        assertThat(a.path("subject").path("track_key").asText()).isEqualTo("TRK1");
        // 乱序的旧点被忽略
        track("TRK1", List.of(point(t0.plusSeconds(5), 25.3, 55.4, 500, null)));
        assertThat(data(get("/alerts/" + a.path("id").asText()), rev1, null).path("hit_count").asInt()).isEqualTo(1);
        // 组织 B 的紧急代码规则
        track("TRK2", List.of(point(t0, 10, 10, 200, "7700")));
        assertThat(count(data(get("/alerts"), b1, null), "rule_id", squawk)).isEqualTo(1);
        assertThat(count(data(get("/alerts"), rev1, null), "rule_id", squawk)).isZero();
        // 告警引用的航迹段由数据/知识服务保留（在告警所属组织下登记）
        String squawkAlert = find(data(get("/alerts"), b1, null), "rule_id", squawk).path("id").asText();
        maintenance.outbound();
        Map<String, Object> seg = STUB.segments.stream().filter(x -> squawkAlert.equals(x.get("ref_id"))).findFirst().orElseThrow();
        assertThat(seg).containsEntry("track_key", "TRK2").containsEntry("org_id", "ORG-B").containsEntry("ref_type", "alert")
                .containsEntry("from", t0.minus(Duration.ofMinutes(30)).toString());
        assertThat(count(data(get("/alerts"), b1, null), "rule_id", geo)).isZero();
    }

    @Test
    void dryRunPrefiltersTrackFactsAndUsesNewestWhenOverLimit() throws Exception {
        String rev = token("E-REV1", "ORG-E", "REVIEWER");
        Instant now = CLOCK.instant();
        String ins = "INSERT INTO biz_rule_fact (org_id, rule_type, subject_key, facts, at) VALUES ('PUBLIC', 'track', ?, ?::jsonb, ?)";
        // 区域内 3 条（不同航迹），区域外 2 条，区域内但类别不同 1 条
        double[][] pts = {{26.0, 56.0}, {26.2, 56.1}, {25.9, 55.8}, {27.5, 56.0}, {26.0, 58.0}};
        for (int i = 0; i < pts.length; i++) {
            admin.update(ins, "track:PF" + i, "{\"category\":\"zz_pf\",\"track_kind\":\"AIR\",\"position\":[[" + pts[i][0] + "," + pts[i][1] + "]]}",
                    java.sql.Timestamp.from(now.minusSeconds(600 + i)));
        }
        admin.update(ins, "track:PFX", "{\"category\":\"zz_other\",\"track_kind\":\"AIR\",\"position\":[[26.0,56.0]]}",
                java.sql.Timestamp.from(now.minusSeconds(700)));
        try {
            JsonNode dry = data(post("/alert-rules:dry-run"), rev, Map.of("type", "geofence", "name", "x", "severity", "low",
                    "conditions", List.of(Map.of("field", "category", "op", "in", "value", List.of("zz_pf")),
                            Map.of("field", "position", "op", "within_km", "value", Map.of("lat", 26.0, "lng", 56.0), "radius_km", 50))));
            assertThat(dry.path("facts_scanned").asLong()).isEqualTo(3); // 数据库预筛选后只剩区域内、类别相同的
            assertThat(dry.path("matched").asLong()).isEqualTo(3);
            assertThat(dry.path("alerts").asLong()).isEqualTo(3);
            assertThat(dry.path("truncated").asBoolean()).isFalse();
            assertThat(dry.has("covered_from")).isFalse();
            assertThat(dry.path("unarchived_sample_minutes").asLong()).isEqualTo(30);
            // 超出上限：只算最近的 20 万条，返回实际覆盖的起始时间
            admin.update("INSERT INTO biz_rule_fact (org_id, rule_type, subject_key, facts, at) SELECT 'PUBLIC', 'track', 'track:MANY' || (g % 50), "
                    + "'{\"category\":\"zz_many\",\"track_kind\":\"AIR\",\"position\":[[1,1]]}'::jsonb, ?::timestamptz - g * interval '1 second' "
                    + "FROM generate_series(1, 200005) g", java.sql.Timestamp.from(now));
            JsonNode big = data(post("/alert-rules:dry-run"), rev, Map.of("type", "track_anomaly", "name", "x", "severity", "low",
                    "conditions", List.of(Map.of("field", "category", "op", "eq", "value", "zz_many"))));
            assertThat(big.path("truncated").asBoolean()).isTrue();
            assertThat(big.path("facts_scanned").asLong()).isEqualTo(200_000);
            assertThat(Instant.parse(big.path("covered_from").asText())).isEqualTo(now.minusSeconds(200_000));
        } finally {
            admin.update("DELETE FROM biz_rule_fact WHERE facts->>'category' IN ('zz_pf', 'zz_other', 'zz_many')");
        }
    }

    @Test
    void unarchivedTrackFactsAreSampledLessOften() throws Exception {
        Instant t0 = Instant.parse("2026-12-05T03:00:00Z");
        // 保存的航迹：每 10 分钟记录一个点；只判断不保存的（态势全球）：每 30 分钟一个
        List<Map<String, Object>> kept = new ArrayList<>();
        List<Map<String, Object>> global = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            kept.add(point(t0.plusSeconds(660L * i), 30.0 + i * 0.1, 40.0, 300, null));
            Map<String, Object> g = point(t0.plusSeconds(660L * i), 31.0 + i * 0.1, 41.0, 300, null);
            g.put("archive", false);
            global.add(g);
        }
        track("TRKS1", kept);
        track("TRKS2", global);
        String q = "SELECT count(*) FROM biz_rule_fact WHERE rule_type = 'track' AND subject_key = ?";
        assertThat(admin.queryForObject(q, Integer.class, "track:TRKS1")).isEqualTo(4);
        assertThat(admin.queryForObject(q, Integer.class, "track:TRKS2")).isEqualTo(2); // 第 0、33 分钟
    }

    @Test
    void trackRulesFilterByCategoryAndKind() throws Exception {
        // 态势全球航迹带细分类别：规则可以只看军机（或某类船舶）
        String rev = token("E-REV1", "ORG-E", "REVIEWER");
        String rule = publishRule(rev, token("E-ADM", "ORG-E", "ORG_ADMIN"), Map.of("type", "track_anomaly", "name", "军机超高速 E",
                "severity", "high", "conditions", List.of(Map.of("field", "category", "op", "in", "value", List.of("military")),
                        Map.of("field", "track_kind", "op", "eq", "value", "AIR"),
                        Map.of("field", "ground_speed_kt", "op", "gt", "value", 600))));
        Instant t0 = Instant.parse("2026-12-04T03:00:00Z");
        Map<String, Object> civil = point(t0, 10.0, -30.0, 650, null);
        civil.put("category", "commercial");
        civil.put("archive", false);
        track("TRKF1", List.of(civil));
        assertThat(count(data(get("/alerts"), rev, null), "rule_id", rule)).isZero();
        Map<String, Object> mil = point(t0, 10.5, -30.5, 650, null);
        mil.put("category", "military");
        mil.put("archive", false);
        track("TRKF2", List.of(mil));
        JsonNode a = find(data(get("/alerts"), rev, null), "rule_id", rule);
        assertThat(a.path("subject").path("track_key").asText()).isEqualTo("TRKF2");
        assertThat(a.path("subject").path("category").asText()).isEqualTo("military");
        // 类别只能用等于、不等于、属于
        call(post("/alert-rules"), rev, Map.of("type", "track_anomaly", "name", "x", "severity", "low",
                "conditions", List.of(Map.of("field", "category", "op", "gt", "value", 1))), 400);
    }

    @Test
    void climbRateIgnoresRepeatedAndGlitchedPoints() throws Exception {
        String rev = token("E-REV1", "ORG-E", "REVIEWER");
        String rule = publishRule(rev, token("E-ADM", "ORG-E", "ORG_ADMIN"), Map.of("type", "track_anomaly", "name", "急速下降 E",
                "severity", "high", "conditions", List.of(Map.of("field", "altitude_ft", "op", "gt", "value", 8000),
                        Map.of("field", "climb_fpm", "op", "lt", "value", -6000))));
        Instant t0 = Instant.parse("2026-12-03T06:13:08Z");
        // 来源停更 4 分钟：35575 英尺的同一位置被反复取到，然后一次跳到 20800 英尺（实际是 5 分钟的正常下降，约 3000 英尺/分）
        track("TRKE1", List.of(alt(point(t0, 23.406, 56.453, 387.7, null), 35575),
                alt(point(t0.plusSeconds(60), 23.406, 56.453, 387.70001220703125, null), 35575),
                alt(point(t0.plusSeconds(240), 23.406, 56.453, 387.7, null), 35575)));
        track("TRKE1", List.of(alt(point(t0.plusSeconds(300), 23.695, 55.831, 352.4, null), 20800)));
        assertThat(count(data(get("/alerts"), rev, null), "rule_id", rule)).isZero();
        // 位置没动、高度大幅跳变：数据错误，不判
        track("TRKE2", List.of(alt(point(t0, 24.784, 57.937, 566.7, null), 30325),
                alt(point(t0.plusSeconds(16), 24.784, 57.937, 566.7, null), 16525)));
        assertThat(count(data(get("/alerts"), rev, null), "rule_id", rule)).isZero();
        // 跳点（2026-12-29 实例：占位地址 000001 的点从迪拜 23000 英尺跳到釜山 1100 英尺，相隔 62 秒）：
        // 推算地速不可能，当作新航迹的起点，不算下降率；跳回来也一样
        // （另一架飞机在 15000 英尺，高于规则的 8000 英尺下限：若按同一航迹计算，下降率约 −8000 英尺/分会误报）
        track("TRKE4", List.of(alt(point(t0, 24.74021, 55.17697, 362, null), 23000),
                alt(point(t0.plusSeconds(62), 35.08838, 128.6883, 300, null), 15000),
                alt(point(t0.plusSeconds(126), 35.06426, 128.70483, 300, null), 15000),
                alt(point(t0.plusSeconds(300), 24.83119, 55.34154, 362, null), 23000)));
        assertThat(count(data(get("/alerts"), rev, null), "rule_id", rule)).isZero();
        // 真实的急速下降（位置在变）照常告警
        track("TRKE3", List.of(alt(point(t0, 25.0, 55.0, 400, null), 30000),
                alt(point(t0.plusSeconds(60), 25.05, 55.05, 400, null), 22000)));
        assertThat(count(data(get("/alerts"), rev, null), "rule_id", rule)).isEqualTo(1);
    }

    @Test
    void trackLinksFindCallsignTracksInTheWindowOnly() throws Exception {
        Instant t0 = Instant.parse("2026-12-06T06:00:00Z");
        track("a1b2c3", List.of(cs(point(t0, 25.0, 55.0, 400, null), "LNK77"), cs(point(t0.plusSeconds(60), 25.01, 55.01, 400, null), "LNK77")));
        var weak = trackLinks.forEntity(Map.of("callsign", "lnk 77"), t0.minusSeconds(3600), t0.plusSeconds(3600));
        assertThat(weak).extracting(com.basira.biz.track.TrackLinks.Link::trackKey).containsExactly("a1b2c3");
        assertThat(weak.get(0).strength()).isEqualTo("weak");
        assertThat(trackLinks.forEntity(Map.of("callsign", "LNK77"), t0.plusSeconds(7200), t0.plusSeconds(9000))).isEmpty();
        // 有 ICAO24 时只用强对应
        assertThat(trackLinks.forEntity(Map.of("callsign", "LNK77", "icao24", "A1B2C4"), t0.minusSeconds(3600), t0.plusSeconds(3600)))
                .extracting(com.basira.biz.track.TrackLinks.Link::trackKey).containsExactly("a1b2c4");
    }

    @Test
    void trackFeaturesAreRecordedAsMergedSegments() throws Exception {
        String rev = token("E-REV1", "ORG-E", "REVIEWER");
        Instant t0 = Instant.parse("2026-12-05T06:00:00Z");
        // 两个相邻的 7700 点并成一段；20 分钟后在 150 公里外出现：信号中断
        track("TRKF1", List.of(point(t0, 25.0, 55.0, 400, "7700"), point(t0.plusSeconds(60), 25.03, 55.03, 400, "7700"),
                point(t0.plusSeconds(1260), 25.03, 56.5, 400, null)));
        JsonNode f = data(get("/track-features/TRKF1?from=" + t0.minusSeconds(60) + "&to=" + t0.plusSeconds(3600)), rev, null);
        JsonNode squawk = find(f, "feature", "emergency_squawk");
        assertThat(squawk.path("from").asText()).isEqualTo(t0.toString());
        assertThat(squawk.path("to").asText()).isEqualTo(t0.plusSeconds(60).toString());
        assertThat(squawk.path("points").asInt()).isEqualTo(2);
        assertThat(find(f, "feature", "transponder_gap").path("detail").path("km").asInt()).isGreaterThan(100);
        // 时间段不相交时查不到；参数不合法时拒绝
        assertThat(data(get("/track-features/TRKF1?from=" + t0.plusSeconds(7200) + "&to=" + t0.plusSeconds(9000)), rev, null)).isEmpty();
        call(get("/track-features/TRKF1?from=" + t0 + "&to=" + t0.plus(Duration.ofDays(40))), rev, null, 400);
        call(get("/track-features/bad-key?from=" + t0 + "&to=" + t0.plusSeconds(60)), rev, null, 400);
    }

    @Test
    void identityMismatchRuleUsesCallsignChangesAndAddresses() throws Exception {
        String rev = token("E-REV1", "ORG-E", "REVIEWER");
        String adm = token("E-ADM", "ORG-E", "ORG_ADMIN");
        // 布尔字段只接受 true / false
        call(post("/alert-rules"), rev, Map.of("type", "track_anomaly", "name", "x", "severity", "low",
                "conditions", List.of(Map.of("field", "identity_mismatch", "op", "eq", "value", "yes"))), 400);
        call(post("/alert-rules"), rev, Map.of("type", "track_anomaly", "name", "x", "severity", "low",
                "conditions", List.of(Map.of("field", "reg_country", "op", "gt", "value", 1))), 400);
        String rule = publishRule(rev, adm, Map.of("type", "track_anomaly", "name", "身份不符 E", "severity", "high",
                "conditions", List.of(Map.of("field", "identity_mismatch", "op", "eq", "value", true),
                        Map.of("field", "callsign_changed", "op", "eq", "value", true))));
        Instant t0 = Instant.parse("2026-12-04T06:00:00Z");
        // 同一航班号换写法（IATA → ICAO）：不告警；占位呼号（地址本身）不参与比较
        track("896558", List.of(cs(point(t0, 25.0, 55.0, 400, null), "G9258"),
                cs(point(t0.plusSeconds(60), 25.01, 55.01, 400, null), "896558"),
                cs(point(t0.plusSeconds(120), 25.02, 55.02, 400, null), "ABY258")));
        assertThat(count(data(get("/alerts"), rev, null), "rule_id", rule)).isZero();
        // 下一批中航班号变了（上一个有效呼号从库里读出）：告警，证据中有变化前的呼号
        track("896558", List.of(cs(point(t0.plusSeconds(400), 25.05, 55.05, 400, null), "ABY999")));
        JsonNode a = find(data(get("/alerts"), rev, null), "rule_id", rule);
        JsonNode detail = data(get("/alerts/" + a.path("id").asText()), rev, null);
        assertThat(detail.toString()).contains("\"prev_callsign\":\"ABY258\"").contains("callsign_changed");
    }

    static Map<String, Object> cs(Map<String, Object> point, String callsign) {
        point.put("callsign", callsign);
        return point;
    }

    static Map<String, Object> alt(Map<String, Object> point, int altitudeFt) {
        point.put("altitude_ft", altitudeFt);
        return point;
    }

    @Test
    void overviewFeedTargetsAndBriefFollowOpenAlerts() throws Exception {
        String rev = token("D-REV1", "ORG-D", "REVIEWER");
        // 没有告警：简报不调用模型
        int before = STUB.modelCalls.size();
        JsonNode empty = data(post("/overview/brief"), rev, Map.of("target", "zh"));
        assertThat(empty.path("fallback").asBoolean()).isTrue();
        assertThat(STUB.modelCalls).hasSize(before);

        String rule = publishRule(rev, token("D-ADM", "ORG-D", "ORG_ADMIN"), Map.of("type", "track_anomaly", "name", "紧急代码 D",
                "severity", "critical", "conditions", List.of(Map.of("field", "squawk", "op", "eq", "value", "7700"))));
        Instant t0 = Instant.parse("2026-12-02T08:00:00Z");
        track("TRKD1", List.of(point(t0, 24.9, 55.1, 410, "7700")));
        JsonNode ov = data(get("/overview"), rev, null);
        JsonNode a = find(ov.path("feed"), "rule_id", rule);
        assertThat(a.path("rule_name").asText()).isEqualTo("紧急代码 D");
        assertThat(a.path("position").path("lat").asDouble()).isEqualTo(24.9);
        assertThat(a.path("position").path("speed_kt").asDouble()).isEqualTo(410);
        JsonNode target = find(ov.path("targets"), "track_key", "TRKD1");
        assertThat(target.path("severity").asText()).isEqualTo("critical");
        assertThat(target.path("callsign").asText()).isEqualTo("TST01");
        assertThat(target.path("alert_ids").toString()).contains(a.path("id").asText());
        assertThat(ov.has("work_queue")).isTrue();

        // 简报：以用户本人的令牌调用模型摘要，材料中有告警标题和位置
        JsonNode brief = data(post("/overview/brief"), rev, Map.of("target", "zh"));
        assertThat(brief.path("fallback").asBoolean()).isFalse();
        assertThat(brief.path("summary").asText()).contains("紧急代码");
        assertThat(brief.path("counts").path("critical").asInt()).isEqualTo(1);
        String[] call = STUB.modelCalls.get(STUB.modelCalls.size() - 1);
        assertThat(call[0]).isEqualTo("POST /model/v1/summarize");
        assertThat(call[1]).isEqualTo("Bearer " + rev);
        assertThat(call[2]).contains("紧急代码 D").contains("24.9").contains("\"target\":\"zh\"");
        // 模型不可用：返回计数，由工作台按规则生成简报
        STUB.summarizeFails = true;
        try {
            JsonNode fb = data(post("/overview/brief"), rev, Map.of());
            assertThat(fb.path("fallback").asBoolean()).isTrue();
            assertThat(fb.path("counts").path("critical").asInt()).isEqualTo(1);
            assertThat(fb.path("error_code").asText()).isEqualTo("ME-LIMIT-0001");
        } finally {
            STUB.summarizeFails = false;
        }
        // 关闭后不再出现在告警流中
        String id = a.path("id").asText();
        data(post("/alerts/" + id + ":acknowledge"), rev, Map.of("reason", "核实"));
        data(post("/alerts/" + id + ":investigate"), rev, Map.of("reason", "核实"));
        data(post("/alerts/" + id + ":false_positive"), rev, Map.of("reason", "误报"));
        assertThat(count(data(get("/overview"), rev, null).path("feed"), "rule_id", rule)).isZero();
    }

    // ------------------------------------------------------------------ 审批规则

    @Test
    void approvalCandidatesFallbackWithdrawAndTransfer() throws Exception {
        // 组织 C 没有审核员 → 转给组织管理员
        String cMem = token("C-MEM", "ORG-C", "MEMBER");
        String r1 = data(post("/reports"), cMem, Map.of("title", "C 报告")).path("id").asText();
        assertThat(data(post("/reports/" + r1 + ":submit"), cMem, Map.of()).path("status").asText()).isEqualTo("IN_REVIEW");
        JsonNode task = data(get("/approvals/todo"), token("C-ADM", "ORG-C", "ORG_ADMIN"), null).get(0);
        assertThat(task.path("candidates").toString()).contains("C-ADM");
        approveAs(token("C-ADM", "ORG-C", "ORG_ADMIN"), "report_publish", r1);
        assertThat(data(get("/reports/" + r1), cMem, null).path("status").asText()).isEqualTo("APPROVED");

        // 撤回 → 草稿
        String r2 = data(post("/reports"), cMem, Map.of("title", "C 报告 2")).path("id").asText();
        data(post("/reports/" + r2 + ":submit"), cMem, Map.of());
        String approval = data(get("/reports/" + r2), cMem, null).path("pending_approval").asText();
        data(post("/approvals/" + approval + ":withdraw"), cMem, Map.of("comment", "再改改"));
        assertThat(data(get("/reports/" + r2), cMem, null).path("status").asText()).isEqualTo("DRAFT");

        // 转办：目标必须持有该角色且不是提交人；转给另一名审核员
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String rev2 = token("A-REV2", "ORG-A", "REVIEWER");
        String r3 = data(post("/reports"), rev1, Map.of("title", "A 报告")).path("id").asText();
        data(post("/reports/" + r3 + ":submit"), rev1, Map.of());
        // 审批期间报告被锁定
        JsonNode locked = call(put("/reports/" + r3), rev1, Map.of("expected_version", 2, "body", Map.of("sections",
                List.of(Map.of("key", "summary", "title", "摘要")))), 409);
        assertThat(locked.path("code").asText()).isEqualTo("BIZ-STATE-0002");
        JsonNode t = findTask(rev2, r3);
        assertThat(t.path("candidates").toString()).doesNotContain("A-REV1");
        call(post("/approvals/tasks/" + t.path("task_id").asText() + ":transfer"), rev2, Map.of("to_account_id", "A-REV1"), 400);
        call(post("/approvals/tasks/" + t.path("task_id").asText() + ":transfer"), rev2, Map.of("to_account_id", "A-MEM"), 400);
        // 非候选人不能审批
        call(post("/approvals/tasks/" + t.path("task_id").asText() + ":approve"), token("A-ADM", "ORG-A", "ORG_ADMIN"), Map.of(), 403);
        // 驳回 → 草稿
        data(post("/approvals/tasks/" + t.path("task_id").asText() + ":reject"), rev2, Map.of("comment", "依据不足"));
        assertThat(data(get("/reports/" + r3), rev1, null).path("status").asText()).isEqualTo("DRAFT");
        assertThat(outbox("approval.finished").toString()).contains("REJECTED");
        // 其他组织看不到审批
        call(get("/approvals/" + approval), rev1, null, 404);
    }

    // ------------------------------------------------------------------ 报告

    @org.springframework.boot.test.web.server.LocalServerPort
    int port;

    java.net.http.HttpResponse<String> httpPost(String path, String token, String body) throws Exception {
        return java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(
                        java.net.URI.create("http://localhost:" + port + path)).header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json").POST(java.net.http.HttpRequest.BodyPublishers.ofString(body)).build(),
                java.net.http.HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void copilotAndDraftAreForwardedWithTheUsersToken() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        STUB.modelCalls.clear();
        var r = httpPost("/copilot", mem, "{\"question\":\"船在哪里？\"}");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        assertThat(r.body()).contains("event:delta").contains("你好");
        assertThat(STUB.modelCalls.get(0)[0]).isEqualTo("POST /model/v1/copilot");
        assertThat(STUB.modelCalls.get(0)[1]).isEqualTo("Bearer " + mem);
        assertThat(STUB.modelCalls.get(0)[2]).contains("船在哪里");

        // 起草：章节没有引用时使用整份报告引用的图谱对象（告警不作为资料），会话为报告 ID
        STUB.putEntity("ENT-D1", "ORG-A", "unit", "第 5 分队", Map.of());
        String id = data(post("/reports"), mem, Map.of("title", "起草测试")).path("id").asText();
        data(put("/reports/" + id), mem, Map.of("expected_version", 1, "body", Map.of("sections", List.of(
                Map.of("key", "summary", "title", "摘要", "content", ""),
                Map.of("key", "evidence", "title", "依据", "content", "", "refs", List.of(Map.of("type", "entity", "id", "ENT-D1", "version", 1),
                        Map.of("type", "alert", "id", "ALT-1", "version", 1)))))));
        r = httpPost("/reports/" + id + "/draft", mem, "{\"section_key\":\"summary\",\"language\":\"zh\"}");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(STUB.modelCalls.get(1)[0]).isEqualTo("POST /model/v1/draft");
        JsonNode sent = json.readTree(STUB.modelCalls.get(1)[2]);
        assertThat(sent.path("title").asText()).isEqualTo("摘要");
        assertThat(sent.path("session_id").asText()).isEqualTo(id);
        assertThat(sent.path("objects")).hasSize(1);
        assertThat(sent.path("objects").get(0).path("type").asText()).isEqualTo("entity");
        assertThat(sent.path("objects").get(0).path("id").asText()).isEqualTo("ENT-D1");
        // 不存在的章节；其他组织看不到这份报告
        assertThat(httpPost("/reports/" + id + "/draft", mem, "{\"section_key\":\"nope\"}").statusCode()).isEqualTo(400);
        assertThat(httpPost("/reports/" + id + "/draft", token("B-MEM", "ORG-B", "MEMBER"), "{\"section_key\":\"summary\"}").statusCode())
                .isEqualTo(404);
    }

    @Test
    void excerptsBelongToTheOrgAndNeedAReadableAsset() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String other = token("B-MEM", "ORG-B", "MEMBER");
        STUB.putAsset("AST-EX1", "ORG-A", Map.of("title", "brief.pdf", "source_type", "document"), List.of(), List.of(), List.of());
        JsonNode e = data(post("/excerpts"), mem, Map.of("asset_id", "AST-EX1", "text", "The convoy left at dawn.",
                "segment_id", "SEG-1", "start_ms", 1200, "end_ms", 3400, "note", "时间点"));
        assertThat(e.path("id").asText()).startsWith("EXC");
        assertThat(e.path("created_by").asText()).isEqualTo("A-MEM");
        JsonNode list = data(get("/excerpts").param("asset_id", "AST-EX1"), mem, null);
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("start_ms").asLong()).isEqualTo(1200);
        // 其他组织看不到，也不能删除；看不到的素材不能摘录
        assertThat(data(get("/excerpts").param("asset_id", "AST-EX1"), other, null)).isEmpty();
        call(delete("/excerpts/" + e.path("id").asText()), other, null, null, 404);
        call(post("/excerpts"), other, null, Map.of("asset_id", "AST-EX1", "text", "x"), 404);
        // 参数校验
        call(post("/excerpts"), mem, null, Map.of("asset_id", "AST-EX1", "text", ""), 400);
        call(post("/excerpts"), mem, null, Map.of("asset_id", "AST-EX1", "text", "x", "start_ms", 5, "end_ms", 1), 400);
        // 没有编写权限的账号只能看
        call(post("/excerpts"), token("A-VIEW", "ORG-A", "VIEWER"), null, Map.of("asset_id", "AST-EX1", "text", "x"), 403);
        call(delete("/excerpts/" + e.path("id").asText()), mem, null, null, 200);
        assertThat(data(get("/excerpts").param("asset_id", "AST-EX1"), mem, null)).isEmpty();
    }

    @Test
    void assetClassificationAndLanguageCanBeCorrected() throws Exception {
        Map<String, Object> a = new java.util.LinkedHashMap<>(asset("upload", "截获录音", 0));
        a.put("classification", "INTERNAL");
        a.put("version", 3);
        STUB.putAsset("AST-K1", "ORG-D", a, List.of(), List.of(), List.of());
        String rev = token("D-REV1", "ORG-D", "REVIEWER");
        // 原因必填；密级只能取密级表中的值；语种为代码
        call(post("/assets/AST-K1:correct"), rev, Map.of("classification", "SECRET"), 400);
        call(post("/assets/AST-K1:correct"), rev, Map.of("classification", "机密", "reason", "x"), 400);
        call(post("/assets/AST-K1:correct"), rev, Map.of("language", "Arabic", "reason", "x"), 400);
        call(post("/assets/AST-K1:correct"), token("B-REV1", "ORG-B", "REVIEWER"), Map.of("classification", "SECRET", "reason", "x"), 404);
        // 升密、改语种：立即生效，记操作人
        JsonNode up = data(post("/assets/AST-K1:correct"), rev, Map.of("classification", "SECRET", "language", "ar", "reason", "来源敏感"));
        assertThat(up.path("status").asText()).isEqualTo("DONE");
        assertThat(STUB.corrections.toString()).contains("D-REV1").contains("SECRET").doesNotContain("approval_id=APR");
        // 降密：走审批，审批通过后经异步队列写入，带审批单号
        STUB.corrections.clear();
        JsonNode down = data(post("/assets/AST-K1:correct"), rev, Map.of("classification", "INTERNAL", "reason", "复核后降密"));
        assertThat(down.path("status").asText()).isEqualTo("PENDING_APPROVAL");
        assertThat(STUB.corrections).isEmpty();
        approveAs(token("D-ADM", "ORG-D", "ORG_ADMIN"), "asset_declassify", "AST-K1"); // 唯一的审核员自己提交 → 组织管理员兜底
        maintenance.outbound();
        assertThat(STUB.corrections.toString()).contains("INTERNAL").contains(down.path("approval_id").asText()).contains("D-REV1");
        assertThat(data(get("/assets/AST-K1/acquisitions"), rev, null).path("corrections")).hasSize(1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void identifierConflictsAreNotLinkedAndOrgsCanSplit() throws Exception {
        String mem = token("C-MEM", "ORG-C", "MEMBER");
        // 同名船、MMSI 不同（评审 Z10）：不得自动关联，新建实体并生成标“识别码冲突”的合并建议
        STUB.putAsset("AST-N1", "ORG-C", asset("ais", "AIS 1", 0), List.of(mention("m1", "Al Noor", "vessel", Map.of("mmsi", "470111111"))),
                List.of(), List.of(segment("AL NOOR MMSI 470111111")));
        assertThat(machineStored("ORG-C", "AST-N1", "T1")).isTrue();
        STUB.putAsset("AST-N2", "ORG-C", asset("ais", "AIS 2", 10), List.of(mention("m1", "AL NOOR", "vessel", Map.of("mmsi", "422 222 222"))),
                List.of(), List.of(segment("AL NOOR MMSI 422222222")));
        assertThat(machineStored("ORG-C", "AST-N2", "T1")).isTrue();
        List<Map<String, Object>> noor = STUB.entities.values().stream()
                .filter(e -> "ORG-C".equals(e.get("org_id")) && "vessel".equals(e.get("type")) && ((String) e.get("label")).equalsIgnoreCase("al noor"))
                .toList();
        assertThat(noor).hasSize(2);
        JsonNode sug = find(data(get("/merge-suggestions"), mem, null), "asset_id", "AST-N2");
        assertThat(sug.path("reason").toString()).contains("identifier_conflicts").contains("422222222").contains("470111111");
        assertThat(admin.queryForList("SELECT basis FROM biz_identity_asset WHERE asset_id = 'AST-N2'", String.class))
                .containsExactly("identifier");

        // 已有的同名实体没有识别码（运行环境实测发现）：第一次按名称关联时写回 MMSI，下一份不同 MMSI 的提及才能识别出冲突
        STUB.putEntity("ENT-WOLF", "ORG-C", "vessel", "Sea Wolf", Map.of());
        STUB.putAsset("AST-W1", "ORG-C", asset("ais", "AIS W1", 0), List.of(mention("m1", "SEA WOLF", "vessel", Map.of("mmsi", "470 333 333"))),
                List.of(), List.of(segment("SEA WOLF MMSI 470333333")));
        assertThat(machineStored("ORG-C", "AST-W1", "T1")).isTrue();
        assertThat(STUB.entities.get("ENT-WOLF").get("identifiers").toString()).contains("470333333");
        STUB.putAsset("AST-W2", "ORG-C", asset("ais", "AIS W2", 10), List.of(mention("m1", "Sea Wolf", "vessel", Map.of("mmsi", "422444444"))),
                List.of(), List.of(segment("Sea Wolf MMSI 422444444")));
        assertThat(machineStored("ORG-C", "AST-W2", "T1")).isTrue();
        assertThat(STUB.entities.values().stream().filter(e -> "Sea Wolf".equals(e.get("label")) && "ORG-C".equals(e.get("org_id")))).hasSize(2);
        assertThat(find(data(get("/merge-suggestions"), mem, null), "asset_id", "AST-W2").path("candidate_ids").toString()).contains("ENT-WOLF");
        assertThat(STUB.entities.get("ENT-WOLF").get("identifiers").toString()).doesNotContain("422444444");

        // 组织内拆分（评审 Z11）：候选实体直接拆分
        String keep = (String) noor.get(0).get("id");
        String other = (String) noor.get(1).get("id");
        STUB.merges.add(new java.util.LinkedHashMap<>(Map.of("keep", keep, "org", "ORG-C", "merge_ids", List.of(other))));
        JsonNode list = data(get("/graph/entities/" + keep + "/merges"), mem, null);
        assertThat(list.toString()).contains(other).contains("evidence_after");
        call(get("/graph/entities/" + keep + "/merges"), token("B-REV1", "ORG-B", "REVIEWER"), null, 404);
        int ver = (Integer) noor.get(0).get("version");
        call(post("/graph/entities/" + keep + ":split"), mem, Map.of("merged_id", other, "expected_version", ver), 400); // 原因必填
        call(post("/graph/entities/" + keep + ":split"), mem, Map.of("merged_id", "ENT-NOPE", "expected_version", ver, "reason", "x"), 409);
        JsonNode done = data(post("/graph/entities/" + keep + ":split"), mem, Map.of("merged_id", other, "expected_version", ver, "reason", "同名不同船"));
        assertThat(done.path("status").asText()).isEqualTo("SPLIT");
        assertThat(STUB.splits.stream().filter(x -> keep.equals(x.get("keep")))).hasSize(1);

        // 可信实体：走实体拆分审批，通过后经异步队列拆分
        STUB.splits.removeIf(x -> keep.equals(x.get("keep")));
        STUB.entities.get(keep).put("tier", "TRUSTED");
        JsonNode pending = data(post("/graph/entities/" + keep + ":split"), mem, Map.of("merged_id", other, "expected_version", ver, "reason", "同名不同船"));
        assertThat(pending.path("status").asText()).isEqualTo("PENDING_APPROVAL");
        assertThat(STUB.splits.stream().filter(x -> keep.equals(x.get("keep")))).isEmpty();
        approveAs(token("C-ADM", "ORG-C", "ORG_ADMIN"), "entity_split", "MRG-" + other);
        maintenance.outbound();
        assertThat(STUB.splits.stream().filter(x -> keep.equals(x.get("keep"))).toList().toString())
                .contains(pending.path("approval_id").asText());
    }

    @Test
    void processRolesAreCheckedAndFallbackIsRecorded() throws Exception {
        String adm = token("D-ADM", "ORG-D", "ORG_ADMIN");
        java.util.function.Function<String, Map<String, Object>> node = role -> Map.of("nodes",
                List.of(Map.of("name", "审批", "role_code", role, "mode", "ANY")), "reason", "测试");
        // 保存时校验节点角色（评审 Z28）：不存在、不能审批、内容审批读不到内容的角色都拒绝
        call(put("/admin/processes/report_publish"), adm, node.apply("REVIWER"), 400);
        call(put("/admin/processes/report_publish"), adm, node.apply("MEMBER"), 400);
        call(put("/admin/processes/report_publish"), adm, node.apply("ORG_ADMIN"), 400);
        call(put("/admin/processes/report_publish"), adm, Map.of("nodes", node.apply("REVIEWER").get("nodes")), 400); // 没有原因
        // 只有一名审核员：可以保存，但给出警告；原因被保存；通知本组织
        JsonNode saved = data(put("/admin/processes/report_publish"), adm, node.apply("REVIEWER"));
        assertThat(saved.path("warnings").toString()).contains("SINGLE_HOLDER").contains("REVIEWER");
        assertThat(saved.path("reason").asText()).isEqualTo("测试");
        assertThat(outbox("biz.process.changed").toString()).contains("report_publish");
        // 规则发布只要求能审批：组织管理员可以
        data(put("/admin/processes/alert_rule_publish"), adm, node.apply("ORG_ADMIN"));
        // 平台模板同样按角色模板校验
        call(put("/admin/process-templates/report_publish"), platformToken("P-SYS", "SYS_ADMIN"),
                Map.of("nodes", List.of(Map.of("name", "审批", "role_code", "ORG_ADMIN", "mode", "ANY"))), 400);

        // 唯一的审核员自己提交：没有合格的审批人，转给组织管理员，并在审批记录中留痕、发事件
        String rev = token("D-REV1", "ORG-D", "REVIEWER");
        String id = data(post("/reports"), rev, Map.of("title", "兜底测试", "classification", "INTERNAL")).path("id").asText();
        data(post("/reports/" + id + ":submit"), rev, Map.of());
        JsonNode t = findTask(adm, id);
        JsonNode detail = data(get("/approvals/" + t.path("approval_id").asText()), rev, null);
        assertThat(detail.path("actions").toString()).contains("FALLBACK").contains("REVIEWER → ORG_ADMIN");
        assertThat(outbox("approval.fallback").toString()).contains(t.path("approval_id").asText());
    }

    /**
     * 决策 10 方案 A：分发范围随提交一起审，审批通过即签发，签发人为审批人；决策 3：审批人能看到审批对象（含提交后有变化的引用），
     * 与审批无关的人看不到；节点配置的兜底角色（方案 B）优先于组织管理员兜底。
     */
    @Test
    void reportApprovalShowsSubjectAndPublishesOnApproval() throws Exception {
        String mem = token("F-MEM", "ORG-F", "MEMBER");
        String rev = token("F-REV1", "ORG-F", "REVIEWER");
        String adm = token("F-ADM", "ORG-F", "ORG_ADMIN");
        // 兜底角色：不存在的、与节点角色相同的都拒绝
        call(put("/admin/processes/report_publish"), adm, Map.of("reason", "测试", "nodes",
                List.of(Map.of("name", "审批", "role_code", "REVIEWER", "mode", "ANY", "fallback_role", "NOPE"))), 400);
        call(put("/admin/processes/report_publish"), adm, Map.of("reason", "测试", "nodes",
                List.of(Map.of("name", "审批", "role_code", "REVIEWER", "mode", "ANY", "fallback_role", "REVIEWER"))), 400);
        // 节点角色在本组织没有合格的人，配置了兜底角色 REVIEWER（直接写入，模拟上级审核员一类的兜底）
        admin.update("""
                INSERT INTO biz_process_def (id, org_id, biz_type, version, enabled, nodes, created_by, created_at, reason)
                VALUES ('PDF-F1', 'ORG-F', 'report_publish', 1, true,
                  '[{"name":"审批","role_code":"PUBLIC_CURATOR","mode":"ANY","fallback_role":"REVIEWER"}]'::jsonb, 'F-ADM', now(), '测试')""");
        STUB.putEntity("ENT-F10", "ORG-F", "unit", "第 10 分队", Map.of());
        String id = data(post("/reports"), mem, Map.of("title", "审批即签发", "classification", "INTERNAL")).path("id").asText();
        data(put("/reports/" + id), mem, Map.of("expected_version", 1, "body", Map.of("sections", List.of(
                Map.of("key", "summary", "title", "摘要", "content", "第 10 分队转场。",
                        "refs", List.of(Map.of("type", "entity", "id", "ENT-F10", "version", 1)))))));
        JsonNode sub = data(post("/reports/" + id + ":submit"), mem, Map.of("recipients", List.of(Map.of("kind", "ORG")), "require_ack", true));
        assertThat(sub.path("status").asText()).isEqualTo("IN_REVIEW");
        JsonNode t = findTask(rev, id);
        String apr = t.path("approval_id").asText();
        assertThat(data(get("/approvals/" + apr), rev, null).path("actions").toString()).contains("PUBLIC_CURATOR → REVIEWER");
        assertThat(outbox("approval.fallback").toString()).doesNotContain(apr);
        // 审批人看到正文、分发范围和引用；引用在提交后有变化时标出
        JsonNode view = data(get("/approvals/" + apr + "/subject"), rev, null);
        assertThat(view.path("kind").asText()).isEqualTo("report");
        assertThat(view.path("sections").toString()).contains("第 10 分队转场");
        assertThat(view.path("distribution").path("require_ack").asBoolean()).isTrue();
        assertThat(view.path("refs").get(0).path("changed").asBoolean()).isFalse();
        STUB.entities.get("ENT-F10").put("version", 2);
        assertThat(data(get("/approvals/" + apr + "/subject"), rev, null).path("refs").get(0).path("changed").asBoolean()).isTrue();
        call(get("/approvals/" + apr + "/subject"), adm, null, 404); // 与本审批无关
        // 审批通过即签发，签发人为审批人
        data(post("/approvals/tasks/" + t.path("task_id").asText() + ":approve"), rev, Map.of("comment", "同意"));
        JsonNode after = data(get("/reports/" + id), mem, null);
        assertThat(after.path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(after.path("published_by").asText()).isEqualTo("F-REV1");
        assertThat(outbox("biz.report.published").toString().replace(" ", "")).contains(id).contains("\"require_ack\":true");
    }

    /** 评审 Z27：签发前核查依据。引用的实体被否决后，审批人不能同意（可以退回）；审批页标出失效的引用。 */
    @Test
    void reportWithInvalidatedReferenceCannotBePublished() throws Exception {
        String mem = token("F-MEM", "ORG-F", "MEMBER");
        String rev = token("F-REV1", "ORG-F", "REVIEWER");
        STUB.putEntity("ENT-F20", "ORG-F", "unit", "第 20 分队", Map.of());
        String id = data(post("/reports"), mem, Map.of("title", "依据核查", "classification", "INTERNAL")).path("id").asText();
        data(put("/reports/" + id), mem, Map.of("expected_version", 1, "body", Map.of("sections", List.of(
                Map.of("key", "summary", "title", "摘要", "content", "第 20 分队。",
                        "refs", List.of(Map.of("type", "entity", "id", "ENT-F20", "version", 1)))))));
        data(post("/reports/" + id + ":submit"), mem, Map.of("recipients", List.of(Map.of("kind", "ORG"))));
        JsonNode t = findTask(rev, id);
        STUB.entities.get("ENT-F20").put("state", "denied");
        JsonNode view = data(get("/approvals/" + t.path("approval_id").asText() + "/subject"), rev, null);
        assertThat(view.path("refs").get(0).path("blocking").asText()).isEqualTo("state:denied");
        JsonNode err = call(post("/approvals/tasks/" + t.path("task_id").asText() + ":approve"), rev, Map.of("comment", "同意"), 409);
        assertThat(err.path("message").asText()).contains("ENT-F20");
        assertThat(data(get("/reports/" + id), mem, null).path("status").asText()).isEqualTo("IN_REVIEW");
        data(post("/approvals/tasks/" + t.path("task_id").asText() + ":reject"), rev, Map.of("comment", "依据已失效"));
        assertThat(data(get("/reports/" + id), mem, null).path("status").asText()).isEqualTo("DRAFT");
    }

    /** 评审 Z29：已签发报告在本组织内按分发范围阅读；作者、签发人、审核员始终可读；草稿不受影响。 */
    @Test
    void publishedReportIsReadableOnlyByItsRecipients() throws Exception {
        String mem = token("F-MEM", "ORG-F", "MEMBER");
        String rev = token("F-REV1", "ORG-F", "REVIEWER");
        String other = token("F-MEM2", "ORG-F", "MEMBER");
        String recipient = token("F-MEM3", "ORG-F", "MEMBER");
        String id = data(post("/reports"), mem, Map.of("title", "限定分发", "classification", "INTERNAL")).path("id").asText();
        data(put("/reports/" + id), mem, Map.of("expected_version", 1, "body", Map.of("sections", List.of(
                Map.of("key", "summary", "title", "摘要", "content", "只发给 F-MEM3。")))));
        assertThat(data(get("/reports"), other, null).findValuesAsText("id")).contains(id); // 草稿：本组织可见（编辑权限另行控制）
        data(post("/reports/" + id + ":submit"), mem, Map.of("recipients", List.of(Map.of("kind", "ACCOUNT", "account_id", "F-MEM3"))));
        approveAs(rev, "report_publish", id);
        assertThat(data(get("/reports/" + id), mem, null).path("status").asText()).isEqualTo("PUBLISHED");
        assertThat(data(get("/reports/" + id), recipient, null).path("recipients").get(0).path("account_id").asText()).isEqualTo("F-MEM3");
        data(get("/reports/" + id), rev, null);
        call(get("/reports/" + id), other, null, 404);
        call(get("/reports/" + id + "/snapshot"), other, null, 404);
        assertThat(data(get("/reports"), other, null).findValuesAsText("id")).doesNotContain(id);
        assertThat(data(get("/reports"), recipient, null).findValuesAsText("id")).contains(id);
        data(get("/reports/" + id + "/snapshot"), recipient, null);
    }

    /** 评审 Z31：可信对象降级必须经审核员审批，通过后数据服务降级；审批期间该对象不能直接修改（审批期间锁定）。 */
    @Test
    void trustedEntityDemotionNeedsApprovalAndLocksTheEntity() throws Exception {
        String mem = token("F-MEM", "ORG-F", "MEMBER");
        String rev = token("F-REV1", "ORG-F", "REVIEWER");
        Map<String, Object> e = STUB.putEntity("ENT-F31", "ORG-F", "unit", "第 31 分队", Map.of());
        call(post("/graph/entities/ENT-F31:demote"), mem, Map.of("reason", "核实有误", "expected_version", 1), 409); // 不在可信层
        e.put("tier", "TRUSTED");
        call(post("/graph/entities/ENT-F31:demote"), mem, Map.of("expected_version", 1), 400); // 必须写原因
        JsonNode r = data(post("/graph/entities/ENT-F31:demote"), mem, Map.of("reason", "来源被证伪", "expected_version", 1));
        assertThat(r.path("status").asText()).isEqualTo("PENDING_APPROVAL");
        // 审批期间：不能修改属性，也不能录入属性值；补充证据不受限制
        JsonNode err = call(post("/graph/changes"), mem, Map.of("reason", "改名", "entities",
                List.of(Map.of("id", "ENT-F31", "expected_version", 1, "label", "第 31 支队"))), 409);
        assertThat(err.path("message").asText()).contains("ENT-F31");
        call(post("/graph/changes"), mem, Map.of("reason", "补属性", "property_values",
                List.of(Map.of("entity", "ENT-F31", "property", "strength", "value", 100))), 409);
        // 审批人看到降级对象和原因
        JsonNode t = findTask(rev, "ENT-F31");
        assertThat(t.path("biz_type").asText()).isEqualTo("trust_demote");
        JsonNode view = data(get("/approvals/" + t.path("approval_id").asText() + "/subject"), rev, null);
        assertThat(view.path("reason").asText()).isEqualTo("来源被证伪");
        assertThat(view.path("still_trusted").asBoolean()).isTrue();
        data(post("/approvals/tasks/" + t.path("task_id").asText() + ":approve"), rev, Map.of("comment", "同意降级"));
        maintenance.outbound();
        assertThat(STUB.demotes).anyMatch(d -> "ENT-F31".equals(d.get("id")) && "来源被证伪".equals(d.get("reason"))
                && t.path("approval_id").asText().equals(d.get("approval_id")));
        assertThat(STUB.entities.get("ENT-F31").get("tier")).isEqualTo("CANDIDATE");
        // 审批结束后可以修改
        data(post("/graph/changes"), mem, Map.of("reason", "改名", "entities",
                List.of(Map.of("id", "ENT-F31", "expected_version", 2, "label", "第 31 支队"))));
    }

    /** 评审 Z58：规则正则超时（按未命中处理）留下失败记录，可以重试、忽略；失败计入指标。 */
    @Test
    void ruleTimeoutIsRecordedAndCanBeRetriedOrIgnored() throws Exception {
        String rev = token("G-REV1", "ORG-G", "REVIEWER");
        String rule = publishRule(rev, token("G-ADM", "ORG-G", "ORG_ADMIN"), Map.of("type", "content", "name", "回溯过多",
                "severity", "low", "conditions", List.of(Map.of("field", "text", "op", "regex", "value", "(a+)+$"))));
        STUB.putAsset("AST-G1", "ORG-G", asset("news", "Report", 0), List.of(), List.of(),
                List.of(segment("a".repeat(5000) + "!")));
        machineStored("ORG-G", "AST-G1", "T1");
        JsonNode list = data(get("/alert-rules/failures"), rev, null);
        JsonNode f = find(list, "rule_id", rule);
        assertThat(f.path("kind").asText()).isEqualTo("TIMEOUT");
        assertThat(f.path("subject_key").asText()).isEqualTo("asset:AST-G1");
        assertThat(f.path("status").asText()).isEqualTo("NEW");
        assertThat(f.path("retryable").asBoolean()).isTrue();
        String fid = f.path("id").asText();
        // 同一主体再次失败：同一条记录，次数加一
        machineStored("ORG-G", "AST-G1", "T2");
        assertThat(find(data(get("/alert-rules/failures"), rev, null), "rule_id", rule).path("attempts").asInt()).isEqualTo(2);
        // 重试仍然超时：记录保持未处理
        assertThat(data(post("/alert-rules/failures/" + fid + ":retry"), rev, null).path("result").asText()).isEqualTo("FAILED_AGAIN");
        assertThat(find(data(get("/alert-rules/failures"), rev, null), "rule_id", rule).path("status").asText()).isEqualTo("NEW");
        data(post("/alert-rules/failures/" + fid + ":ignore"), rev, null);
        call(post("/alert-rules/failures/" + fid + ":ignore"), rev, null, 409);
        assertThat(data(get("/alert-rules/failures?status=NEW"), rev, null).findValuesAsText("id")).doesNotContain(fid);
        // 其他组织看不到；普通成员无权查看
        assertThat(data(get("/alert-rules/failures"), token("A-REV1", "ORG-A", "REVIEWER"), null).findValuesAsText("id")).doesNotContain(fid);
        call(get("/alert-rules/failures"), token("F-MEM", "ORG-F", "MEMBER"), null, 403);
    }

    /** 评审 Z40：AI 起草段落单独保存、带标识和引用；未确认时不能提交；起草人、确认人由服务端记录。 */
    @Test
    void aiDraftsMustBeConfirmedBeforeSubmitAndAreMarkedInExports() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String id = data(post("/reports"), mem, Map.of("title", "AI 起草标识", "classification", "INTERNAL")).path("id").asText();
        Map<String, Object> draft = new LinkedHashMap<>();
        draft.put("text", "分队可能在扩编 [S1]");
        draft.put("turn_id", "CPT-1");
        draft.put("unsupported", true);
        draft.put("status", "CONFIRMED");          // 客户端不能直接写成已确认
        draft.put("created_by", "SOMEONE-ELSE");   // 也不能冒充起草人
        draft.put("citations", List.of(Map.of("label", "S1", "type", "entity", "object_id", "ENT-R1")));
        Map<String, Object> sec = new LinkedHashMap<>(Map.of("key", "summary", "title", "摘要", "content", "分析员写的部分"));
        sec.put("ai_drafts", List.of(draft));
        JsonNode r = data(put("/reports/" + id), mem, Map.of("expected_version", 1, "body", Map.of("sections", List.of(sec))));
        JsonNode d = r.path("body").path("sections").get(0).path("ai_drafts").get(0);
        assertThat(d.path("status").asText()).isEqualTo("PENDING");
        assertThat(d.path("created_by").asText()).isEqualTo("A-MEM");
        assertThat(d.path("citations").get(0).path("object_id").asText()).isEqualTo("ENT-R1");
        String did = d.path("id").asText();
        assertThat(did).startsWith("AID");
        // 客户端生成的 ID 沿用；再次保存同一段落不会重复
        Map<String, Object> second = new LinkedHashMap<>(Map.of("id", "AID-client-0001", "text", "第二段 AI 文字"));
        sec.put("ai_drafts", List.of(Map.of("id", did, "text", "分队可能在扩编 [S1]"), second));
        r = data(put("/reports/" + id), mem, Map.of("expected_version", r.path("version").asInt(), "body", Map.of("sections", List.of(sec))));
        r = data(put("/reports/" + id), mem, Map.of("expected_version", r.path("version").asInt(), "body", Map.of("sections", List.of(sec))));
        assertThat(r.path("body").path("sections").get(0).path("ai_drafts").findValuesAsText("id")).containsExactly(did, "AID-client-0001");

        // 未确认：不能提交
        call(post("/reports/" + id + ":submit"), mem, Map.of(), 409);
        // 没有依据且未修改：确认时必须明确知悉
        Map<String, Object> confirm = new LinkedHashMap<>(Map.of("id", did, "text", "分队可能在扩编 [S1]", "status", "CONFIRMED"));
        sec.put("ai_drafts", List.of(confirm));
        int v = r.path("version").asInt();
        call(put("/reports/" + id), mem, Map.of("expected_version", v, "body", Map.of("sections", List.of(sec))), 400);
        confirm.put("ack_unsupported", true);
        r = data(put("/reports/" + id), mem, Map.of("expected_version", v, "body", Map.of("sections", List.of(sec))));
        d = r.path("body").path("sections").get(0).path("ai_drafts").get(0);
        assertThat(d.path("status").asText()).isEqualTo("CONFIRMED");
        assertThat(d.path("confirmed_by").asText()).isEqualTo("A-MEM");
        assertThat(d.path("turn_id").asText()).isEqualTo("CPT-1");
        assertThat(d.path("edited").asBoolean()).isFalse();
        assertThat(d.has("ack_unsupported")).isFalse();

        // 确认后可以提交；签发件中 AI 段落带标识和来源
        data(post("/reports/" + id + ":submit"), mem, Map.of());
        approveAs(rev1, "report_publish", id);
        data(post("/reports/" + id + ":publish"), mem, Map.of());
        byte[] docx = admin.queryForObject("SELECT docx FROM biz_report_snapshot WHERE report_id = ?", byte[].class, id);
        String xml = null;
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(docx))) {
            for (java.util.zip.ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (e.getName().equals("word/document.xml")) {
                    xml = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        assertThat(xml).contains("分析员写的部分", "[AI-assisted draft, confirmed by A-MEM", "分队可能在扩编 [S1]", "Sources: [S1] entity ENT-R1");
    }

    @Test
    void reportPublishSnapshotCrossOrgAndRevoke() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        STUB.putEntity("ENT-R1", "ORG-A", "unit", "第 3 无人机分队", Map.of());
        // 密级只能取密级表中的值（评审 Z03）
        call(post("/reports"), mem, Map.of("title", "x", "classification", "机密"), 400);
        JsonNode r = data(post("/reports"), mem, Map.of("title", "无人机分队活动研判", "classification", "CONFIDENTIAL"));
        String id = r.path("id").asText();
        assertThat(r.path("body").path("sections")).hasSize(4); // 默认模板
        Map<String, Object> body = Map.of("sections", List.of(
                Map.of("key", "summary", "title", "摘要", "content", "分队在机场附近活动。\nSecond line with English text.\nالوحدة قرب المطار (رقم 3)."),
                Map.of("key", "evidence", "title", "依据", "content", "见引用", "refs", List.of(Map.of("type", "entity", "id", "ENT-R1", "version", 1)))));
        call(put("/reports/" + id), mem, Map.of("expected_version", 9, "body", body), 409);
        data(put("/reports/" + id), mem, Map.of("expected_version", 1, "body", body));
        data(post("/reports/" + id + ":submit"), mem, Map.of());
        call(post("/reports/" + id + ":publish"), mem, Map.of(), 409); // 未审批
        approveAs(rev1, "report_publish", id);
        JsonNode pub = data(post("/reports/" + id + ":publish"), mem, Map.of("require_ack", true));
        assertThat(pub.path("status").asText()).isEqualTo("PUBLISHED");
        String published = outbox("biz.report.published").toString().replace(" ", "");
        assertThat(published).contains(id).contains("\"require_ack\":true").contains("\"kind\":\"ORG\"");

        // 快照不随引用对象变化
        STUB.entities.get("ENT-R1").put("label", "改过的名称");
        JsonNode snap = data(get("/reports/" + id + "/snapshot"), mem, null);
        assertThat(snap.path("ref_contents").toString()).contains("第 3 无人机分队").doesNotContain("改过的名称");
        byte[] pdf = mvc.perform(get("/internal/reports/" + id + "/snapshot.pdf").param("grant_id", "GRANT-OK")
                        .header("Authorization", "Bearer " + serviceToken("basira-ntf")).header("X-Basira-Org-Id", "ORG-A"))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(new String(pdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        // 同时生成 Word：本组织导出需要导出权限；阿拉伯文段落从右到左
        assertThat(snap.path("docx_sha256").asText()).hasSize(64);
        byte[] docx = admin.queryForObject("SELECT docx FROM biz_report_snapshot WHERE report_id = ?", byte[].class, id);
        assertThat(new String(docx, 0, 2, StandardCharsets.ISO_8859_1)).isEqualTo("PK");
        String xml = null;
        try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(docx))) {
            for (java.util.zip.ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                if (e.getName().equals("word/document.xml")) {
                    xml = new String(zip.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
        }
        assertThat(xml).contains("无人机分队活动研判", "<w:bidi/>", "الوحدة قرب المطار");
        call(get("/reports/" + id + "/snapshot.docx"), rev1, null, 403);
        // 签发不提升任何对象（决策 2 方案 B）
        maintenance.outbound();
        assertThat(STUB.promotes.toString()).doesNotContain("ENT-R1");

        // 跨组织查看：授权有效才返回；只接受通知交付服务
        data(get("/internal/reports/" + id + "/snapshot?grant_id=GRANT-OK"), serviceToken("basira-ntf"), "ORG-A", null);
        call(get("/internal/reports/" + id + "/snapshot?grant_id=GRANT-BAD"), serviceToken("basira-ntf"), "ORG-A", null, 404);
        call(get("/internal/reports/" + id + "/snapshot?grant_id=GRANT-OK"), serviceToken("basira-data"), "ORG-A", null, 403);
        call(get("/reports/" + id), token("B-REV1", "ORG-B", "REVIEWER"), null, 404);
        call(get("/reports/" + id + "/snapshot.pdf"), rev1, null, 403); // 导出需要单独授权

        // 跨组织交付审批：审批人必须能阅读报告（评审 R3-P10、Z28），默认由另一名审核员审批，组织管理员不是候选人
        // 评审 Z30：目标组织必须存在；期限最长 90 天、默认 90 天；指定的接收人必须属于目标组织
        call(post("/reports/" + id + ":cross-org"), rev1, Map.of("target_org_id", "ORG-NOPE"), 400);
        call(post("/reports/" + id + ":cross-org"), rev1, Map.of("target_org_id", "ORG-B",
                "expires_at", java.time.Instant.now().plus(java.time.Duration.ofDays(200)).toString()), 400);
        call(post("/reports/" + id + ":cross-org"), rev1, Map.of("target_org_id", "ORG-B", "target_accounts", List.of("A-MEM")), 400);
        // 跨组织查看只给正文，不带引用对象的原始内容
        assertThat(data(get("/internal/reports/" + id + "/snapshot?grant_id=GRANT-OK"), serviceToken("basira-ntf"), "ORG-A", null)
                .path("ref_contents")).isEmpty();
        assertThat(data(get("/reports/" + id + "/snapshot"), mem, null).path("ref_contents")).isNotEmpty();
        JsonNode cross = data(post("/reports/" + id + ":cross-org"), rev1, Map.of("target_org_id", "ORG-B", "target_accounts", List.of("B-REV1")));
        assertThat(cross.path("approval_id").asText()).isNotEmpty();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> findTask(token("A-ADM", "ORG-A", "ORG_ADMIN"), id)).isInstanceOf(AssertionError.class);
        approveAs(token("A-REV2", "ORG-A", "REVIEWER"), "report_cross_org", id);
        assertThat(outbox("biz.report.cross-org-approved").toString().replace(" ", "")).contains("\"target_org_id\":\"ORG-B\"")
                .contains("expires_at");

        // 撤销：审核员，必须填写原因
        call(post("/reports/" + id + ":revoke"), mem, Map.of("reason", "x"), 403);
        call(post("/reports/" + id + ":revoke"), rev1, Map.of(), 400);
        assertThat(data(post("/reports/" + id + ":revoke"), rev1, Map.of("reason", "依据被推翻")).path("status").asText())
                .isEqualTo("REVOKED");
        assertThat(outbox("biz.report.revoked").toString()).contains(id);
        call(get("/internal/reports/" + id + "/snapshot?grant_id=GRANT-OK"), serviceToken("basira-ntf"), "ORG-A", null, 404);
    }

    // ------------------------------------------------------------------ 研判结论

    /** 评审 R5-P07（1-10 遗留）：依据动摇的结论不能提交；提交后依据动摇时审批不能通过（可以退回）。 */
    @Test
    void assessmentBasisIsFrozenAtSubmit() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String rev = token("A-REV1", "ORG-A", "REVIEWER");
        String id = data(post("/assessments"), mem, Map.of("title", "依据冻结", "statement", "……", "basis", List.of())).path("id").asText();
        data(put("/assessments/" + id), mem, Map.of("expected_version", 1, "state", "analyst_confirmed", "reason", "确认"));
        STUB.assessments.get(id).put("basis_shaken", true);
        call(post("/assessments/" + id + ":submit"), mem, Map.of("expected_version", 2), 409);
        STUB.assessments.get(id).put("basis_shaken", false);
        data(post("/assessments/" + id + ":submit"), mem, Map.of("expected_version", 2));
        // 审批期间证据被作废：同意被拒绝，审批仍在进行，可以退回
        STUB.assessments.get(id).put("basis_shaken", true);
        JsonNode t = findTask(rev, id);
        call(post("/approvals/tasks/" + t.path("task_id").asText() + ":approve"), rev, Map.of("comment", "同意"), 409);
        assertThat(admin.queryForObject("SELECT status FROM biz_approval WHERE biz_id = ?", String.class, id)).isEqualTo("PENDING");
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_outbound WHERE ref_id = ?", Integer.class, id)).isZero();
        data(post("/approvals/tasks/" + t.path("task_id").asText() + ":reject"), rev, Map.of("comment", "依据已变化，请复核后重新提交"));
        assertThat(admin.queryForObject("SELECT status FROM biz_approval WHERE biz_id = ?", String.class, id)).isEqualTo("REJECTED");
    }

    /** 决策 2 方案 C：结论审批默认不提升依据；审批人逐条勾选，印证不足 mid 的须写核实理由；不在依据中的不能勾。 */
    @Test
    void assessmentApprovalPromotesOnlyTickedBasis() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String rev = token("A-REV1", "ORG-A", "REVIEWER");
        for (String[] r : new String[][] {{"REL-PK1", "weak"}, {"REL-PK2", "mid"}, {"REL-PK3", "weak"}}) {
            STUB.relations.put(r[0], new LinkedHashMap<>(Map.of("id", r[0], "org_id", "ORG-A", "source_entity_id", "ENT-PK1",
                    "target_entity_id", "ENT-PK2", "type", "operated_by", "tier", "CANDIDATE", "state", "system_discovered",
                    "corroboration_strength", r[1], "version", 3)));
        }
        String id = data(post("/assessments"), mem, Map.of("title", "逐条勾选", "statement", "……", "basis", List.of(
                Map.of("type", "relation", "id", "REL-PK1"), Map.of("type", "relation", "id", "REL-PK2"),
                Map.of("type", "relation", "id", "REL-PK3")))).path("id").asText();
        data(put("/assessments/" + id), mem, Map.of("expected_version", 1, "state", "analyst_confirmed", "reason", "确认"));
        data(post("/assessments/" + id + ":submit"), mem, Map.of("expected_version", 2));
        String task = findTask(rev, id).path("task_id").asText();
        // 印证 weak、没写理由：不能勾
        call(post("/approvals/tasks/" + task + ":approve"), rev, Map.of("decision", Map.of("promote",
                List.of(Map.of("type", "relation", "id", "REL-PK1")))), 400);
        // 不在依据中：不能勾
        call(post("/approvals/tasks/" + task + ":approve"), rev, Map.of("decision", Map.of("promote",
                List.of(Map.of("type", "relation", "id", "REL-F1", "reason", "电话核实过")))), 400);
        // mid 直接可勾；weak 写了理由可勾；REL-PK3 不勾 → 不提升
        data(post("/approvals/tasks/" + task + ":approve"), rev, Map.of("comment", "同意", "decision", Map.of("promote", List.of(
                Map.of("type", "relation", "id", "REL-PK2"), Map.of("type", "relation", "id", "REL-PK1", "reason", "两个独立信源核实")))));
        int before = STUB.promotes.size();
        maintenance.outbound();
        Map<String, Object> sent = STUB.promotes.subList(before, STUB.promotes.size()).stream()
                .filter(x -> x.toString().contains(id)).findFirst().orElseThrow();
        assertThat(sent.get("include_basis")).isEqualTo(false);
        assertThat(sent.get("relations").toString()).contains("REL-PK1", "REL-PK2").doesNotContain("REL-PK3");
        assertThat(admin.queryForObject("SELECT payload->'decision'->>'promote' FROM biz_approval WHERE biz_id = ?", String.class, id))
                .contains("两个独立信源核实");
    }

    @Test
    void assessmentVerifyPromotesAfterApproval() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        JsonNode a = data(post("/assessments"), mem, Map.of("title", "分队接近机场", "statement", "……", "basis", List.of()));
        String id = a.path("id").asText();
        assertThat(STUB.assessments.get(id).get("author_id")).isEqualTo("A-MEM");
        assertThat(STUB.assessments.get(id).get("valid_until")).isNotNull();
        assertThat(STUB.assessments.get(id).get("reason")).isEqualTo(com.basira.biz.assessment.AssessmentService.CREATE_REASON);
        call(post("/assessments/" + id + ":submit"), mem, Map.of("expected_version", 1), 409); // 未经分析员确认
        data(put("/assessments/" + id), mem, Map.of("expected_version", 1, "state", "analyst_confirmed", "reason", "确认"));
        call(put("/assessments/" + id), mem, Map.of("expected_version", 2, "state", "verified", "reason", "x"), 400);
        data(post("/assessments/" + id + ":submit"), mem, Map.of("expected_version", 2));
        call(put("/assessments/" + id), mem, Map.of("expected_version", 2, "title", "改", "reason", "x"), 409); // 审批期间锁定
        approveAs(token("A-REV1", "ORG-A", "REVIEWER"), "assessment_verify", id);
        assertThat(data(get("/assessments/" + id), mem, null).path("promoting").asBoolean()).isTrue();
        maintenance.outbound();
        JsonNode after = data(get("/assessments/" + id), mem, null);
        assertThat(after.path("promoting").asBoolean()).isFalse();
        assertThat(after.path("state").asText()).isEqualTo("verified");

        // 依据变化标记
        intake.handle(Map.of("event_id", "EVT-BC-" + id, "org_id", "ORG-A"), event("EVT-BC-" + id, "data.assessment.basis-changed", "basira-data",
                "ORG-A", Map.of("assessment_id", id, "title", "x", "author_id", "A-MEM", "changed_objects",
                        List.of(Map.of("object_type", "relation", "object_id", "REL-9", "kind", "updated")))));
        assertThat(data(get("/assessments/" + id), mem, null).path("basis_changed").asBoolean()).isTrue();
        // 第二次变化累加，不覆盖第一次（评审 R5-P07）；有“动摇”的对象时整体标为动摇
        intake.handle(Map.of("event_id", "EVT-BC2-" + id, "org_id", "ORG-A"), event("EVT-BC2-" + id, "data.assessment.basis-changed", "basira-data",
                "ORG-A", Map.of("assessment_id", id, "title", "x", "author_id", "A-MEM", "changed_objects",
                        List.of(Map.of("object_type", "relation", "object_id", "REL-10", "kind", "shaken", "lost_assets", List.of("AST-1"))))));
        JsonNode flagged = data(get("/assessments/" + id), mem, null).path("changed_objects");
        assertThat(flagged.path("objects")).hasSize(2);
        assertThat(flagged.path("shaken").asBoolean()).isTrue();
        // 复核依据：理由必填，处理方式只能是维持或将修改；依据快照更新，原因记入结论版本
        call(post("/assessments/" + id + ":ack-basis"), mem, Map.of(), 400);
        call(post("/assessments/" + id + ":ack-basis"), mem, Map.of("reason", "x", "decision", "IGNORE"), 400);
        data(post("/assessments/" + id + ":ack-basis"), mem, Map.of("reason", "REL-10 的证据已由新素材补充，结论维持", "decision", "KEEP"));
        assertThat(STUB.assessments.get(id).get("rebaseline_reason").toString()).startsWith("维持：").contains("A-MEM");
        assertThat(data(get("/assessments/" + id), mem, null).path("basis_changed").asBoolean()).isFalse();
    }

    // ------------------------------------------------------------------ 公共图谱

    @Test
    void publicIssuesAndCuration() throws Exception {
        String mem = token("A-MEM", "ORG-A", "MEMBER");
        String cur = token("P-CUR1", "PUBLIC", "PUBLIC_CURATOR");
        String issue = data(post("/public-graph/issues"), mem, Map.of("object_type", "entity", "object_id", "ENT-P1",
                "description", "MMSI 错误")).path("id").asText();
        assertThat(admin.queryForObject("SELECT org_id FROM biz_public_issue WHERE id = ?", String.class, issue)).isEqualTo("PUBLIC");
        assertThat(outbox("biz.public-graph.issue-reported").toString()).contains("Sea Star");
        assertThat(admin.queryForObject("SELECT payload->>'org_id' FROM sdk_outbox WHERE payload->>'type' = 'biz.public-graph.issue-reported' LIMIT 1",
                String.class)).isEqualTo("PUBLIC");
        call(get("/admin/public-graph/issues"), mem, null, 403);
        assertThat(find(data(get("/admin/public-graph/issues"), cur, null), "id", issue).path("reporter_org").asText()).isEqualTo("ORG-A");
        data(post("/admin/public-graph/issues/" + issue + ":handle"), cur, Map.of("status", "RESOLVED", "resolution", "已修正"));
        // 组织自己的对象不能作为公共错误报告
        STUB.putEntity("ENT-A9", "ORG-A", "person", "Someone", Map.of());
        call(post("/public-graph/issues"), mem, Map.of("object_type", "entity", "object_id", "ENT-A9", "description", "x"), 400);

        // 否决、恢复公共关系
        Map<String, Object> rel = new LinkedHashMap<>(Map.of("id", "REL-P1", "org_id", "PUBLIC", "source_entity_id", "ENT-P1",
                "target_entity_id", "ENT-P1", "type", "located_at", "tier", "CANDIDATE", "state", "system_discovered", "version", 1));
        STUB.relations.put("REL-P1", rel);
        data(post("/admin/public-graph/relations/REL-P1:deny"), cur, Map.of("expected_version", 1, "reason", "错误抽取"));
        assertThat(rel.get("state")).isEqualTo("denied");
        call(post("/admin/public-graph/relations/REL-P1:deny"), cur, Map.of("expected_version", 2, "reason", "x"), 409);
        data(post("/admin/public-graph/relations/REL-P1:restore"), cur, Map.of("expected_version", 2, "reason", "恢复"));
        assertThat(rel.get("state")).isEqualTo("system_discovered");
        call(post("/admin/public-graph/relations/REL-P1:deny"), mem, Map.of("expected_version", 3, "reason", "x"), 403);

        // 合并后拆分公共实体（以公共组织身份转给数据/知识服务）
        data(post("/admin/public-graph/entities/ENT-P1:merge"), cur, Map.of("merge_ids", List.of("ENT-P2"), "expected_version", 1,
                "reason", "同一船舶"));
        assertThat(data(get("/admin/public-graph/entities/ENT-P1/merges"), cur, null).get(0).path("merged_id").asText()).isEqualTo("ENT-P2");
        assertThat(data(post("/admin/public-graph/entities/ENT-P1:split"), cur, Map.of("merged_id", "ENT-P2", "expected_version", 2,
                "reason", "不是同一船舶")).path("split_id").asText()).isEqualTo("ENT-P2");
        Map<String, Object> sp = STUB.splits.get(STUB.splits.size() - 1);
        assertThat(sp.get("org")).isEqualTo("PUBLIC");
        assertThat(sp.get("reason")).isEqualTo("不是同一船舶");
        call(post("/admin/public-graph/entities/ENT-P1:split"), mem, Map.of("merged_id", "ENT-P2", "expected_version", 2, "reason", "x"), 403);

        // 公共实体属性值：管理员人工录入、撤回抽错的值（以公共组织身份转给数据/知识服务）
        data(post("/admin/public-graph/entities/ENT-P1/property-values"), cur, Map.of("reason", "舰型抽错",
                "values", List.of(Map.of("property", "vessel_type", "value", "naval_auxiliary", "note", "远征海上基地舰")),
                "retract", List.of(Map.of("id", "PV-X1", "reason", "背景知识猜测"))));
        Map<String, Object> sent = STUB.changeBodies.get(STUB.changeBodies.size() - 1);
        assertThat(sent).containsEntry("reason", "舰型抽错").containsEntry("curated", true);
        assertThat(sent.get("property_values").toString()).contains("kind=manual", "naval_auxiliary", "ENT-P1", "远征海上基地舰");
        assertThat(sent.get("retract_property_values").toString()).contains("PV-X1");
        call(post("/admin/public-graph/entities/ENT-P1/property-values"), cur, Map.of("reason", "x"), 400);
        // 管理台浏览（公共数据管理员没有工作台读取权限）：只返回公共组织的对象
        assertThat(data(get("/admin/public-graph/resolve").param("names", "Sea Star"), cur, null).toString()).contains("ENT-P1");
        STUB.putEntity("ENT-A8", "ORG-A", "vessel", "Org Only Hull", Map.of());
        assertThat(data(get("/admin/public-graph/resolve").param("names", "Org Only Hull"), cur, null)).isEmpty();
        call(get("/admin/public-graph/resolve").param("names", "Sea Star"), mem, null, 403);
        // 浏览列表：模糊匹配，只含公共实体
        JsonNode list = data(get("/admin/public-graph/entities").param("q", "sea"), cur, null);
        assertThat(list.path("items").toString()).contains("ENT-P1").doesNotContain("ENT-A8");
        assertThat(data(get("/admin/public-graph/entities"), cur, null).path("items").toString()).doesNotContain("ENT-A8");
        call(get("/admin/public-graph/entities"), mem, null, 403);
        JsonNode sg = data(post("/admin/public-graph/subgraph"), cur, Map.of("seed_ids", List.of("ENT-P1", "ENT-A8")));
        assertThat(sg.path("nodes").toString()).contains("ENT-P1").doesNotContain("ENT-A8");
        assertThat(data(get("/admin/public-graph/entities/ENT-P1/property-values").param("include_retracted", "true"), cur, null)
                .get(0).path("include_retracted").asBoolean()).isTrue();
        call(get("/admin/public-graph/entities/ENT-P1/property-values"), mem, null, 403);
        call(post("/admin/public-graph/entities/ENT-P1/property-values"), mem, Map.of("reason", "x",
                "values", List.of(Map.of("property", "flag", "value", "US"))), 403);
    }

    // ------------------------------------------------------------------ 工作台降级

    @Test
    void overviewDegradesWhenDataServiceFails() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        data(post("/watchlists"), rev1, Map.of("name", "关注公共船舶", "items", List.of(Map.of("kind", "ENTITY", "value", "ENT-P1"))));
        JsonNode ok = data(get("/overview"), rev1, null);
        assertThat(ok.path("partial").asBoolean()).isFalse();
        assertThat(ok.path("watched_entities").toString()).contains("Sea Star");
        STUB.entityFails = true;
        JsonNode partial = data(get("/overview"), rev1, null);
        assertThat(partial.path("partial").asBoolean()).isTrue();
        assertThat(partial.path("missing").toString()).contains("watched_entities");
        assertThat(partial.has("alerts_open")).isTrue();
        // 下游拒绝时返回本服务的错误码
        STUB.entityFails = false;
        assertThat(call(post("/graph/relations/REL-NONE:verify"), rev1, Map.of("expected_version", 1), 404).path("code").asText())
                .isEqualTo("BIZ-NOTFOUND-0001");
    }

    @Test
    void graphPatternRulesFireOnGraphChangesAndDryRunReplaysFacts() throws Exception {
        String rev1 = token("A-REV1", "ORG-A", "REVIEWER");
        String adm = token("A-ADM", "ORG-A", "ORG_ADMIN");
        Map<String, Object> def = Map.of("type", "graph_pattern", "name", "新增指挥关系", "severity", "high",
                "conditions", List.of(Map.of("field", "change", "op", "eq", "value", "relation_created"),
                        Map.of("field", "relation_type", "op", "eq", "value", "commands"),
                        Map.of("field", "entity_type", "op", "in", "value", List.of("unit"))));
        String rule = publishRule(rev1, adm, def);
        STUB.putEntity("ENT-G1", "ORG-A", "unit", "第 7 旅", Map.of());
        STUB.putEntity("ENT-G2", "ORG-A", "unit", "第 3 营", Map.of());
        Map<String, Object> rel = new LinkedHashMap<>(Map.of("id", "REL-G1", "org_id", "ORG-A", "type", "commands",
                "source_entity_id", "ENT-G1", "target_entity_id", "ENT-G2", "tier", "CANDIDATE", "state", "system_discovered", "version", 1));
        STUB.relations.put("REL-G1", rel);
        String eid = "EVT-G-" + IDS.incrementAndGet();
        assertThat(intake.handle(Map.of("event_id", eid, "org_id", "ORG-A"), event(eid, "data.graph.changed", "basira-data", "ORG-A",
                Map.of("objects", List.of(Map.of("object_type", "relation", "object_id", "REL-G1", "version", 1),
                        Map.of("object_type", "assessment", "object_id", "ASM-X", "version", 1)), "evidence_ids", List.of(),
                        "reason", "extraction")))).isTrue();
        Map<String, Object> alert = admin.queryForMap("SELECT id, title, subject::text AS subject FROM biz_alert WHERE rule_id = ?", rule);
        assertThat((String) alert.get("title")).contains("新增指挥关系").contains("第 7 旅 → 第 3 营");
        assertThat((String) alert.get("subject")).contains("REL-G1");
        // 同一事件重复投递不重复处理；关系更新（版本 2）不满足“新建”
        assertThat(intake.handle(Map.of("event_id", eid, "org_id", "ORG-A"), event(eid, "data.graph.changed", "basira-data", "ORG-A",
                Map.of("objects", List.of(Map.of("object_type", "relation", "object_id", "REL-G1", "version", 1)))))).isFalse();
        rel.put("version", 2);
        String eid2 = "EVT-G-" + IDS.incrementAndGet();
        intake.handle(Map.of("event_id", eid2, "org_id", "ORG-A"), event(eid2, "data.graph.changed", "basira-data", "ORG-A",
                Map.of("objects", List.of(Map.of("object_type", "relation", "object_id", "REL-G1", "version", 2)))));
        assertThat(admin.queryForObject("SELECT hit_count FROM biz_alert WHERE rule_id = ?", Integer.class, rule)).isEqualTo(1);

        // 试运行：重放记录的事实（两次图谱变化），不写入告警
        int alertsBefore = admin.queryForObject("SELECT count(*) FROM biz_alert", Integer.class);
        JsonNode dry = data(post("/alert-rules:dry-run"), rev1, def);
        assertThat(dry.path("facts_scanned").asLong()).isGreaterThanOrEqualTo(2);
        assertThat(dry.path("matched").asLong()).isEqualTo(1);
        assertThat(dry.path("alerts").asLong()).isEqualTo(1);
        assertThat(dry.path("samples").get(0).path("subject_key").asText()).isEqualTo("relation:REL-G1");
        assertThat(dry.path("sampled").asBoolean()).isFalse();
        Map<String, Object> any = new LinkedHashMap<>(def);
        any.put("conditions", List.of(Map.of("field", "relation_type", "op", "eq", "value", "commands")));
        JsonNode dry2 = data(post("/alert-rules:dry-run"), rev1, any);
        assertThat(dry2.path("matched").asLong()).isEqualTo(2);
        assertThat(dry2.path("alerts").asLong()).isEqualTo(1);        // 抑制期内合并
        assertThat(dry2.path("merged_hits").asLong()).isEqualTo(1);
        any.put("threshold", 3);
        assertThat(data(post("/alert-rules:dry-run"), rev1, any).path("alerts").asLong()).isZero();
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_alert", Integer.class)).isEqualTo(alertsBefore);
        // 其他组织看不到本组织的事实
        assertThat(data(post("/alert-rules:dry-run"), token("B-REV1", "ORG-B", "REVIEWER"), any).path("facts_scanned").asLong()).isZero();
        // 航迹规则的试运行使用抽样的公共事实
        assertThat(data(post("/alert-rules:dry-run"), rev1, Map.of("type", "geofence", "name", "x", "severity", "low",
                "conditions", List.of(Map.of("field", "ground_speed_kt", "op", "gt", "value", 1)))).path("sampled").asBoolean()).isTrue();
    }

    // ------------------------------------------------------------------ 工具

    /** 创建规则、提交、由审批人通过。 */
    String publishRule(String creator, String approver, Map<String, Object> body) throws Exception {
        String id = data(post("/alert-rules"), creator, body).path("id").asText();
        assertThat(data(post("/alert-rules/" + id + ":submit"), creator, null).path("status").asText()).isEqualTo("PENDING_APPROVAL");
        approveAs(approver, "alert_rule_publish", id);
        assertThat(data(get("/alert-rules/" + id), creator, null).path("status").asText()).isEqualTo("PUBLISHED");
        return id;
    }

    JsonNode findTask(String approver, String bizId) throws Exception {
        for (JsonNode t : data(get("/approvals/todo"), approver, null)) {
            if (bizId.equals(t.path("biz_id").asText())) {
                return t;
            }
        }
        throw new AssertionError("No task for " + bizId);
    }

    void approveAs(String approver, String bizType, String bizId) throws Exception {
        JsonNode t = findTask(approver, bizId);
        assertThat(t.path("biz_type").asText()).isEqualTo(bizType);
        data(post("/approvals/tasks/" + t.path("task_id").asText() + ":approve"), approver, Map.of("comment", "同意"));
    }

    boolean machineStored(String org, String assetId, String taskId) throws Exception {
        String eid = "EVT-" + IDS.incrementAndGet();
        return intake.handle(Map.of("event_id", eid, "org_id", org), event(eid, "data.machine.stored", "basira-data", org,
                Map.of("asset_id", assetId, "task_id", taskId, "model_name", "x", "model_version", "1")));
    }

    void track(String key, List<Map<String, Object>> points) throws Exception {
        String eid = "EVT-" + IDS.incrementAndGet();
        intake.handle(Map.of("event_id", eid, "org_id", "PUBLIC"), event(eid, "source.track.batch", "basira-source", "PUBLIC",
                Map.of("track_key", key, "track_kind", "AIR", "points", points)));
    }

    static Map<String, Object> point(Instant ts, double lat, double lng, double speed, String squawk) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("ts", ts.toString());
        p.put("lat", lat);
        p.put("lng", lng);
        p.put("speed_kt", speed);
        p.put("altitude_ft", 12000);
        p.put("callsign", "TST01");
        if (squawk != null) {
            p.put("squawk", squawk);
        }
        return p;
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

    static Map<String, Object> asset(String sourceType, String title, int minutesAgo) {
        return Map.of("source_type", sourceType, "title", title, "language", "en",
                "captured_at", Instant.now().minus(Duration.ofMinutes(minutesAgo)).toString());
    }

    static Map<String, Object> mention(String id, String text, String type, Map<String, String> ids) {
        return Map.of("id", id, "segment_id", "SEG-1", "text", text, "entity_type", type, "identifiers", ids, "confidence", 0.9);
    }

    static Map<String, Object> assertion(String id, String subject, String object, String type) {
        return Map.of("id", id, "subject_mention_id", subject, "object_mention_id", object, "relation_type", type,
                "snippet", subject + " " + type + " " + object, "segment_id", "SEG-1", "confidence", 0.8);
    }

    static Map<String, Object> segment(String text) {
        return Map.of("id", "SEG-1", "seq", 0, "text", text, "language", "en");
    }

    Map<String, Object> orgEntity(String org, String label) {
        return STUB.entities.values().stream().filter(e -> org.equals(e.get("org_id")) && label.equals(e.get("label")))
                .findFirst().orElseThrow(() -> new AssertionError("No entity " + label));
    }

    int changesCalls() {
        return (int) STUB.calls.stream().filter(c -> c.startsWith("POST /graph/changes")).count();
    }

    List<String> outbox(String type) {
        return admin.queryForList("SELECT payload::text FROM sdk_outbox WHERE payload->>'type' = ? ORDER BY id", String.class, type);
    }

    static JsonNode find(JsonNode list, String field, String value) {
        for (JsonNode n : list) {
            if (value.equals(n.path(field).asText())) {
                return n;
            }
        }
        throw new AssertionError("No element with " + field + "=" + value + " in " + list);
    }

    static int count(JsonNode list, String field, String value) {
        int n = 0;
        for (JsonNode x : list) {
            if (value.equals(x.path(field).asText())) {
                n++;
            }
        }
        return n;
    }

    /** 死信接口（SDK 提供）：只有系统管理员能用；重放交给本服务的事件处理逻辑，失败仍保留；丢弃须写原因。 */
    @Test
    void deadLetters() throws Exception {
        call(get("/admin/dead-letters"), token("A-ADM", "ORG-A", "ORG_ADMIN"), null, 403);
        String sys = platformToken("P-SYS", "SYS_ADMIN");
        String bad = "EVT-" + IDS.incrementAndGet();
        String good = "EVT-" + IDS.incrementAndGet();
        java.util.function.BiConsumer<String, String> put = (eid, payload) -> deadLetters.record(new com.basira.sdk.event.DeadLetterStore.Incoming(
                "iam.events-dlt", 0, IDS.incrementAndGet(), "iam.events", 0, 1L, "basira-biz", "k",
                Map.of("event_id", eid, "org_id", "PLATFORM"), payload, "java.lang.IllegalStateException", "boom", "stack", Instant.now()));
        // 伪造来源的停用事件：重放仍然失败
        put.accept(bad, event(bad, "iam.org.disabled", "basira-source", "PLATFORM", Map.of("org_id", "ORG-DLT")));
        put.accept(good, event(good, "iam.org.disabled", "basira-iam", "PLATFORM", Map.of("org_id", "ORG-DLT")));

        JsonNode list = data(get("/admin/dead-letters?status=NEW"), sys, null);
        assertThat(list.path("permission").asText()).isEqualTo("biz.dead-letter:manage");
        assertThat(list.path("counts").path("NEW").asInt()).isGreaterThanOrEqualTo(2);
        long badId = -1, goodId = -1;
        for (JsonNode it : list.path("items")) {
            if (it.path("event_id").asText().equals(bad)) badId = it.path("id").asLong();
            if (it.path("event_id").asText().equals(good)) goodId = it.path("id").asLong();
        }
        assertThat(badId).isPositive();
        assertThat(goodId).isPositive();
        assertThat(data(get("/admin/dead-letters/" + goodId), sys, null).path("payload").asText()).contains("iam.org.disabled");

        JsonNode failed = call(post("/admin/dead-letters/" + badId + "/replay"), sys, Map.of(), 409);
        assertThat(failed.path("code").asText()).isEqualTo("SDK-STATE-0003");
        JsonNode after = data(get("/admin/dead-letters/" + badId), sys, null);
        assertThat(after.path("status").asText()).isEqualTo("NEW");
        assertThat(after.path("replay_attempts").asInt()).isEqualTo(1);
        assertThat(after.path("last_replay_error").asText()).isNotBlank();

        assertThat(data(post("/admin/dead-letters/" + goodId + "/replay"), sys, Map.of()).path("status").asText()).isEqualTo("REPLAYED");
        assertThat(admin.queryForObject("SELECT count(*) FROM biz_disabled_org WHERE org_id = 'ORG-DLT'", Integer.class)).isEqualTo(1);
        assertThat(call(post("/admin/dead-letters/" + goodId + "/replay"), sys, Map.of(), 409).path("code").asText()).isEqualTo("SDK-STATE-0001");

        call(post("/admin/dead-letters/" + badId + "/discard"), sys, Map.of("note", " "), 400);
        assertThat(data(post("/admin/dead-letters/" + badId + "/discard"), sys, Map.of("note", "伪造来源，无需处理")).path("status").asText())
                .isEqualTo("DISCARDED");
        call(post("/admin/dead-letters/999999999/replay"), sys, Map.of(), 404);
    }

    static String platformToken(String sub, String role) {
        Instant now = Instant.now();
        Map<String, Object> c = new HashMap<>();
        c.put("iss", "basira-iam");
        c.put("sub", sub);
        c.put("jti", "J-" + System.nanoTime());
        c.put("sid", "SES-" + sub);
        c.put("acct_type", "PLATFORM");
        c.put("org_id", "PLATFORM");
        c.put("org_type", "PLATFORM");
        c.put("roles", List.of("ROLE-" + role));
        c.put("authz_ver", 1);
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

    static String serviceToken(String service) {
        Instant now = Instant.now();
        Map<String, Object> c = new HashMap<>();
        c.put("iss", "basira-iam");
        c.put("sub", "svc:" + service);
        c.put("jti", "J-" + System.nanoTime());
        c.put("acct_type", "SERVICE");
        c.put("svc_perms", List.of());
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plusSeconds(7200)));
        return new TokenSigner(KEY).sign(c);
    }

    JsonNode call(MockHttpServletRequestBuilder req, String token, Object body, int status) throws Exception {
        return call(req, token, null, body, status);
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

    JsonNode data(MockHttpServletRequestBuilder req, String token, Object body) throws Exception {
        return call(req, token, null, body, 200).path("data");
    }

    JsonNode data(MockHttpServletRequestBuilder req, String token, String org, Object body) throws Exception {
        return call(req, token, org, body, 200).path("data");
    }

    static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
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
