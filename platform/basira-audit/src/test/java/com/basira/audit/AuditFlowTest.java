package com.basira.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.basira.audit.chain.AnchorService;
import com.basira.audit.chain.AnchorSigner;
import com.basira.audit.ingest.AuditWriter;
import com.basira.audit.support.Maintenance;
import com.basira.audit.support.OrgScope;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.crypto.Digests;
import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.security.SessionRevocationChecker;
import com.basira.sdk.security.SnapshotPermissionResolver;
import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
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
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * 端到端：真实启动服务，数据库以只有 INSERT/SELECT 权限的应用账号连接；账号权限服务、对象存储由 {@link StubServices} 模拟。
 * 审计事件直接交给 {@link AuditWriter}（等同于从某个 Kafka 分区收到）；本服务自己产生的审计事件从 outbox 取出再送回写入器。
 * 每个测试使用不同的日期，校验范围互不干扰。对应《审计服务详细设计》第 11 章的测试项。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(AuditFlowTest.Beans.class)
class AuditFlowTest {

    static final String DB = TestPostgres.createDatabase("audit");
    static final RSAKey KEY;
    static final StubServices STUB;
    static final MutableClock CLOCK = new MutableClock();
    static final Path PRIVATE_KEY;
    static final Path PUBLIC_KEY;
    static final AtomicLong IDS = new AtomicLong();
    static final Instant TODAY = Instant.now().truncatedTo(ChronoUnit.DAYS);

    static {
        try {
            KEY = new RSAKeyGenerator(2048).keyID("k1").generate();
            STUB = new StubServices(KEY);
            KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
            PRIVATE_KEY = Files.createTempFile("audit-sign", ".pem");
            PUBLIC_KEY = Files.createTempFile("audit-verify", ".pem");
            Files.writeString(PRIVATE_KEY, "-----BEGIN PRIVATE KEY-----\n"
                    + Base64.getMimeEncoder().encodeToString(kp.getPrivate().getEncoded()) + "\n-----END PRIVATE KEY-----\n");
            Files.writeString(PUBLIC_KEY, Base64.getEncoder().encodeToString(kp.getPublic().getEncoded()));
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
        r.add("audit.anchor.private-key-file", PRIVATE_KEY::toString);
        r.add("audit.anchor.public-key-file", PUBLIC_KEY::toString);
        r.add("audit.store.endpoint", () -> STUB.uri() + "/s3");
        r.add("audit.store.access-key", () -> "test");
        r.add("audit.store.secret-key", () -> "test");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired AuditWriter writer;
    @Autowired Maintenance maintenance;
    @Autowired AnchorService anchors;
    @Autowired AnchorSigner signer;
    @Autowired OrgScope orgScope;
    @Autowired JdbcTemplate jdbc;
    @Autowired SnapshotPermissionResolver permissions;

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
        CLOCK.set(null);
    }

    // ------------------------------------------------------------------ 哈希链

    @Test
    void chainDetectsTamperingAndDeletion() throws Exception {
        Instant day = TODAY.minus(Duration.ofDays(20));
        CLOCK.set(day.plus(Duration.ofHours(9)));
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            Map<String, Object> e = event("svc-chain/aaaa", i + 1, "U-1", "ORG-A", "data.asset:create", day.plusSeconds(3600 + i));
            e.put("changes", Map.of("title", List.of("b" + i, "a" + i), "a_first", List.of(1, 2)));
            ids.add((String) e.get("audit_id"));
            assertThat(writer.write(50, bytes(e))).isEqualTo(AuditWriter.Result.STORED);
        }
        // 重复投递按 audit_id 去重
        Map<String, Object> again = event("svc-chain/aaaa", 1, "U-1", "ORG-A", "data.asset:create", day.plusSeconds(3600));
        again.put("audit_id", ids.get(0));
        assertThat(writer.write(50, bytes(again))).isEqualTo(AuditWriter.Result.DUPLICATE);

        List<Map<String, Object>> rows = admin.queryForList(
                "SELECT seq, prev_hash, hash, changes FROM au_record WHERE chain_id = 50 ORDER BY seq");
        assertThat(rows).hasSize(6);
        assertThat(rows.get(0).get("prev_hash")).isEqualTo("0".repeat(64));
        assertThat(rows.get(1).get("prev_hash")).isEqualTo(rows.get(0).get("hash"));
        // 规范化 JSON：键按字典序
        assertThat((String) rows.get(0).get("changes")).isEqualTo("{\"a_first\":[1,2],\"title\":[\"b0\",\"a0\"]}");

        // 应用账号不能修改、删除
        assertThatThrownBy(() -> orgScope.run(Orgs.PLATFORM, () ->
                jdbc.update("UPDATE au_record SET reason = 'x' WHERE chain_id = 50"))).hasMessageContaining("au_record");
        assertThatThrownBy(() -> orgScope.run(Orgs.PLATFORM, () ->
                jdbc.update("DELETE FROM au_record WHERE chain_id = 50"))).hasMessageContaining("au_record");
        // 表所有者也被触发器拒绝
        assertThatThrownBy(() -> admin.update("DELETE FROM au_record WHERE chain_id = 50")).rootCause().hasMessageContaining("append-only");

        CLOCK.set(null);
        String auditor = platformToken("P-AUD", "SEC_AUDITOR");
        Map<String, Object> range = Map.of("from", day.toString(), "to", day.plus(Duration.ofDays(1)).toString());
        JsonNode ok = data(post("/verifications"), auditor, range);
        assertThat(ok.path("result").asText()).isEqualTo("PASS");
        assertThat(ok.path("records").asInt()).isEqualTo(6);

        // 绕过触发器（超级用户关闭触发器）改一条内容、删一条
        bypass("UPDATE au_record SET reason = 'tampered' WHERE chain_id = 50 AND seq = 2");
        bypass("DELETE FROM au_record WHERE chain_id = 50 AND seq = 4");
        JsonNode bad = data(post("/verifications"), auditor, range);
        assertThat(bad.path("result").asText()).isEqualTo("FAIL");
        List<String> problems = new ArrayList<>();
        bad.path("problems").forEach(p -> problems.add(p.path("seq").asLong() + ":" + p.path("problem").asText()));
        assertThat(problems).contains("2:HASH_MISMATCH", "4:MISSING");
        assertThat(alertRules()).contains("SEC-AUDIT-CHAIN");
        assertThat(data(get("/verifications"), auditor, null).get(0).path("result").asText()).isEqualTo("FAIL");
        // 系统管理员不能校验
        call(post("/verifications"), platformToken("P-SYS", "SYS_ADMIN"), range, 403);
    }

    // ------------------------------------------------------------------ 序号断档、不合格事件

    @Test
    void producerGapsAndMalformedEvents() {
        Instant day = TODAY.minus(Duration.ofDays(18));
        CLOCK.set(day.plus(Duration.ofHours(10)));
        // 发送实例 A：1、2、4 → 缺 3
        for (long s : new long[] {1, 2, 4}) {
            writer.write(3, bytes(event("svc-gap/aaaa", s, "U-1", "ORG-A", "x.y:z", day.plusSeconds(s))));
        }
        // 发送实例 B：1、3，然后 2 迟到（outbox 提交顺序与序号不一致）→ 断档补齐
        for (long s : new long[] {1, 3, 2}) {
            writer.write(4, bytes(event("svc-gap/bbbb", s, "U-1", "ORG-A", "x.y:z", day.plusSeconds(s))));
        }
        List<Map<String, Object>> gaps = admin.queryForList(
                "SELECT producer_instance, expected_seq, received_seq, resolved_at FROM au_gap WHERE producer_instance LIKE 'svc-gap/%' ORDER BY 1");
        assertThat(gaps).hasSize(2);
        assertThat(gaps.get(0).get("expected_seq")).isEqualTo(3L);
        assertThat(gaps.get(0).get("resolved_at")).isNull();
        assertThat(gaps.get(1).get("resolved_at")).isNotNull();

        // 5 分钟内不告警；超过后只告警未补齐的断档，且只告警一次
        maintenance.gaps();
        assertThat(alertSubjects("SEC-AUDIT-GAP")).noneMatch(s -> s.contains("svc-gap/"));
        CLOCK.set(day.plus(Duration.ofHours(10)).plus(Duration.ofMinutes(6)));
        maintenance.gaps();
        maintenance.gaps();
        assertThat(alertSubjects("SEC-AUDIT-GAP").stream().filter(s -> s.contains("svc-gap/"))).hasSize(1)
                .allMatch(s -> s.contains("svc-gap/aaaa"));

        // 不合格事件：原样保存并告警，不丢弃
        assertThat(writer.write(5, "not json".getBytes(StandardCharsets.UTF_8))).isEqualTo(AuditWriter.Result.MALFORMED);
        Map<String, Object> noActor = event("svc-gap/cccc", 1, "U-1", "ORG-A", "x.y:z", day);
        noActor.remove("actor");
        assertThat(writer.write(5, bytes(noActor))).isEqualTo(AuditWriter.Result.MALFORMED);
        Map<String, Object> badOutcome = event("svc-gap/cccc", 1, "U-1", "ORG-A", "x.y:z", day);
        badOutcome.put("outcome", "MAYBE");
        assertThat(writer.write(5, bytes(badOutcome))).isEqualTo(AuditWriter.Result.MALFORMED);
        assertThat(admin.queryForList("SELECT error FROM au_malformed WHERE chain_id = 5", String.class))
                .contains("not a JSON object", "actor", "outcome/level");
        assertThat(alertRules()).contains("SEC-AUDIT-MALFORMED");
    }

    // ------------------------------------------------------------------ 查看范围（三员分立）

    @Test
    void viewScopesFollowSeparationOfDuties() throws Exception {
        Instant day = TODAY.minus(Duration.ofDays(16));
        String p = "svc-scope/" + IDS.incrementAndGet();
        List<Map<String, Object>> evs = List.of(
                platformEvent(p, 1, "P-AUD", "SEC_AUDITOR", "PLATFORM", "audit.log:search", day.plusSeconds(10)),
                platformEvent(p, 2, "P-AUD2", "SEC_AUDITOR", "PLATFORM", "audit.log:search", day.plusSeconds(20)),
                platformEvent(p, 3, "P-SYS", "SYS_ADMIN", "ORG-A", "iam.org:create", day.plusSeconds(30)),
                platformEvent(p, 4, "P-SEC", "SEC_ADMIN", "PLATFORM", "iam.policy:update", day.plusSeconds(40)),
                event(p, 5, "U-A1", "ORG-A", "biz.report:publish", day.plusSeconds(50)),
                event(p, 6, "U-B1", "ORG-B", "biz.report:publish", day.plusSeconds(60)));
        Map<String, String> ids = new HashMap<>();
        for (Map<String, Object> e : evs) {
            writer.write(6, bytes(e));
            @SuppressWarnings("unchecked")
            Map<String, Object> actor = (Map<String, Object>) e.get("actor");
            ids.put((String) actor.get("id"), (String) e.get("audit_id"));
        }
        // ORG-A 账号在 PUBLIC 的操作也属于 ORG-A 管理员的查看范围
        Map<String, Object> pub = event(p, 7, "U-A1", "ORG-A", "data.public:curate", day.plusSeconds(70));
        pub.put("org_id", "PUBLIC");
        writer.write(6, bytes(pub));

        Map<String, Object> q = new LinkedHashMap<>();
        q.put("from", day.toString());
        q.put("to", day.plus(Duration.ofDays(1)).toString());
        q.put("service", "svc-scope");

        String auditor = platformToken("P-AUD", "SEC_AUDITOR");
        assertThat(actors(data(post("/records:search"), auditor, q))).containsExactlyInAnyOrder(
                "P-AUD2", "P-SYS", "P-SEC", "U-A1", "U-B1", "U-A1");
        // 安全管理员只看安全审计员的操作
        assertThat(actors(data(post("/records:search"), platformToken("P-SEC", "SEC_ADMIN"), q)))
                .containsExactlyInAnyOrder("P-AUD", "P-AUD2");
        // 组织管理员：本组织的数据（含平台人员对本组织的操作）+ 本组织账号的操作
        JsonNode orgView = data(post("/records:search"), token("U-AADM", "ORG-A", "ORG_ADMIN"), q);
        assertThat(actors(orgView)).containsExactlyInAnyOrder("P-SYS", "U-A1", "U-A1");
        // 只有安全审计员能看到哈希
        assertThat(orgView.path("items").get(0).has("hash")).isFalse();
        // 系统管理员、普通成员没有任何查看权限
        call(post("/records:search"), platformToken("P-SYS", "SYS_ADMIN"), q, 403);
        call(post("/records:search"), token("U-A1", "ORG-A", "MEMBER"), q, 403);

        // 详情：范围外按不存在处理
        assertThat(data(get("/records/" + ids.get("U-A1")), token("U-AADM", "ORG-A", "ORG_ADMIN"), null)
                .path("action").asText()).isEqualTo("biz.report:publish");
        call(get("/records/" + ids.get("U-B1")), token("U-AADM", "ORG-A", "ORG_ADMIN"), null, 404);
        call(get("/records/" + ids.get("P-AUD")), auditor, null, 404);

        // 分页
        q.put("limit", 2);
        JsonNode page1 = data(post("/records:search"), auditor, q);
        assertThat(page1.path("items")).hasSize(2);
        q.put("cursor", page1.path("next_cursor").asText());
        JsonNode page2 = data(post("/records:search"), auditor, q);
        assertThat(page2.path("items")).hasSize(2);
        assertThat(page2.path("items").get(0).path("occurred_at").asText())
                .isLessThan(page1.path("items").get(1).path("occurred_at").asText());
        q.remove("cursor");
        q.remove("limit");

        // 时间范围必填、最多 31 天
        call(post("/records:search"), auditor, Map.of("from", day.toString()), 400);
        call(post("/records:search"), auditor, Map.of("from", day.minus(Duration.ofDays(40)).toString(), "to", day.toString()), 400);

        // 查看本身也被审计（安全级别），回到审计链后：安全管理员能看到安全审计员的查询，安全审计员看不到自己的
        int pumped = pump();
        assertThat(pumped).isGreaterThanOrEqualTo(8);
        Map<String, Object> self = new LinkedHashMap<>();
        self.put("from", TODAY.minus(Duration.ofDays(1)).toString());
        self.put("to", TODAY.plus(Duration.ofDays(2)).toString());
        self.put("action", "audit.log:*");
        JsonNode secView = data(post("/records:search"), platformToken("P-SEC", "SEC_ADMIN"), self);
        assertThat(secView.path("items")).isNotEmpty();
        secView.path("items").forEach(i -> {
            assertThat(i.path("actor_admin_type").asText()).isEqualTo("SEC_AUDITOR");
            assertThat(i.path("level").asText()).isEqualTo("SECURITY");
            assertThat(i.path("service").asText()).isEqualTo("basira-audit");
        });
        assertThat(secView.path("items").findValuesAsText("changes")).anyMatch(c -> c.contains("svc-scope"));
        JsonNode audView = data(post("/records:search"), auditor, self);
        assertThat(actors(audView)).doesNotContain("P-AUD");

        // 调用链
        String trace = (String) evs.get(4).get("trace_id");
        assertThat(data(get("/traces/" + trace), auditor, null)).hasSize(1);
        JsonNode stats = data(post("/stats"), auditor, Map.of("from", day.toString(), "to", day.plus(Duration.ofDays(1)).toString(),
                "service", "svc-scope"));
        assertThat(stats.path("top_actors").toString()).contains("U-A1").doesNotContain("P-AUD\"");
    }

    // ------------------------------------------------------------------ 安全告警规则

    @Test
    void securityRulesRaiseDeduplicatedAlerts() throws Exception {
        Instant day = TODAY.minus(Duration.ofDays(14));
        String p = "svc-rules/" + IDS.incrementAndGet();
        long[] seq = {0};
        // 登录连续失败：同一账号 10 分钟内 5 次
        for (int i = 0; i < 6; i++) {
            writer.write(7, bytes(login(p, ++seq[0], "unknown", "A-77", "10.0.0.5", "FAILURE", day.plusSeconds(60L * i))));
        }
        assertThat(alertSubjects("SEC-LOGIN-FAIL").stream().filter(s -> s.contains("A-77"))).hasSize(1);
        // 同一地址尝试 10 个不同账号
        for (int i = 0; i < 10; i++) {
            writer.write(7, bytes(login(p, ++seq[0], "unknown", "SPRAY-" + i, "10.9.9.9", "FAILURE", day.plusSeconds(1000 + i))));
        }
        assertThat(alertSubjects("SEC-LOGIN-SPRAY")).anyMatch(s -> s.contains("10.9.9.9"));

        // 管理员从新地址登录（第一次登录不告警）
        writer.write(7, bytes(platformEvent(p, ++seq[0], "P-ADM9", "SEC_ADMIN", "PLATFORM", "iam.policy:read", day.plusSeconds(2000))));
        writer.write(7, bytes(login(p, ++seq[0], "P-ADM9", "P-ADM9", "192.168.1.1", "SUCCESS", day.plusSeconds(2100))));
        writer.write(7, bytes(login(p, ++seq[0], "P-ADM9", "P-ADM9", "192.168.1.1", "SUCCESS", day.plusSeconds(2200))));
        assertThat(alertSubjects("SEC-ADMIN-NEW-IP")).noneMatch(s -> s.contains("P-ADM9"));
        writer.write(7, bytes(login(p, ++seq[0], "P-ADM9", "P-ADM9", "203.0.113.7", "SUCCESS", day.plusSeconds(2300))));
        assertThat(alertSubjects("SEC-ADMIN-NEW-IP")).anyMatch(s -> s.contains("P-ADM9") && s.contains("203.0.113.7"));
        // 登录事件不带角色：按以前记录的管理员身份标注
        assertThat(admin.queryForObject("SELECT actor_admin_type FROM au_record WHERE producer_instance = ? AND producer_seq = ?",
                String.class, p, seq[0])).isEqualTo("SEC_ADMIN");

        // 权限拒绝次数
        for (int i = 0; i < 20; i++) {
            Map<String, Object> d = event(p, ++seq[0], "U-DENY", "ORG-A", "data.content:read", day.plusSeconds(3000 + i));
            d.put("outcome", "DENIED");
            writer.write(7, bytes(d));
        }
        assertThat(alertSubjects("SEC-DENIED-BURST")).anyMatch(s -> s.contains("U-DENY"));

        // 非工作时间的权限变更（周日凌晨 3 点，上海时间）
        ZonedDateTime sunday = ZonedDateTime.ofInstant(day, ZoneId.of("Asia/Shanghai")).withHour(3);
        while (sunday.getDayOfWeek() != java.time.DayOfWeek.SUNDAY) {
            sunday = sunday.minusDays(1);
        }
        writer.write(7, bytes(platformEvent(p, ++seq[0], "P-SEC7", "SEC_ADMIN", "PLATFORM", "iam.role:grant-platform",
                sunday.toInstant())));
        assertThat(alertSubjects("SEC-OFF-HOURS")).anyMatch(s -> s.contains("P-SEC7"));
        // 告警事件发给通知服务：只有编号、标题、级别
        Map<String, Object> ev = admin.queryForMap("""
                SELECT payload::text AS p FROM sdk_outbox WHERE topic = 'audit.alerts' AND payload->'data'->>'rule_code' = 'SEC-LOGIN-SPRAY'
                ORDER BY id DESC LIMIT 1""");
        JsonNode alertEvent = json.readTree((String) ev.get("p"));
        assertThat(alertEvent.path("type").asText()).isEqualTo("audit.alert");
        assertThat(alertEvent.path("data").path("severity").asText()).isEqualTo("high");
        assertThat(alertEvent.path("data").path("title").asText()).isNotBlank();

        // 处理：确认 → 关闭；关闭后不能再确认
        String sec = platformToken("P-SEC", "SEC_ADMIN");
        JsonNode list = data(get("/security-alerts?status=OPEN&limit=200"), sec, null);
        String alertId = null;
        for (JsonNode a : list) {
            if (a.path("rule_code").asText().equals("SEC-DENIED-BURST")) {
                alertId = a.path("id").asText();
            }
        }
        assertThat(alertId).isNotNull();
        assertThat(data(post("/security-alerts/" + alertId + "/ack"), sec, Map.of("note", "核实中")).path("status").asText())
                .isEqualTo("ACKNOWLEDGED");
        assertThat(data(post("/security-alerts/" + alertId + "/close"), platformToken("P-AUD", "SEC_AUDITOR"),
                Map.of("note", "误操作")).path("handled_by").asText()).isEqualTo("P-AUD");
        call(post("/security-alerts/" + alertId + "/ack"), sec, Map.of(), 409);
        call(get("/security-alerts"), platformToken("P-SYS", "SYS_ADMIN"), null, 403);

        // 规则：安全管理员可调阈值；审计链、断档规则不能关闭；安全审计员不能改
        assertThat(data(put("/security-alert-rules/SEC-LOGIN-FAIL"), sec, Map.of("threshold", 8)).path("threshold").asInt())
                .isEqualTo(8);
        call(put("/security-alert-rules/SEC-AUDIT-CHAIN"), sec, Map.of("enabled", false), 400);
        call(put("/security-alert-rules/SEC-LOGIN-FAIL"), platformToken("P-AUD", "SEC_AUDITOR"), Map.of("threshold", 3), 403);
        data(put("/security-alert-rules/SEC-LOGIN-FAIL"), sec, Map.of("threshold", 5));
    }

    // ------------------------------------------------------------------ 锚点、导出

    @Test
    void dailyAnchorAndSignedExport() throws Exception {
        Instant day = TODAY.minus(Duration.ofDays(12));
        CLOCK.set(day.plus(Duration.ofHours(12)));
        String p = "svc-export/" + IDS.incrementAndGet();
        for (int i = 1; i <= 5; i++) {
            Map<String, Object> e = event(p, i, "U-A" + i, "ORG-A", "biz.report:publish", day.plusSeconds(43_000 + i));
            if (i == 3) {
                e.put("reason", "=HYPERLINK(\"http://x\")");
            }
            writer.write(8, bytes(e));
        }
        // 当天未结束时不生成锚点
        LocalDate d = LocalDate.ofInstant(day, ZoneOffset.UTC);
        assertThat(orgScope.call(Orgs.PLATFORM, () -> anchors.anchor(d))).isNull();
        CLOCK.set(day.plus(Duration.ofDays(1)).plus(Duration.ofMinutes(10)));
        Map<String, Object> a = orgScope.call(Orgs.PLATFORM, () -> anchors.anchor(d));
        assertThat(a).isNotNull();
        assertThat(orgScope.call(Orgs.PLATFORM, () -> anchors.anchor(d))).isNull();
        assertThat(STUB.objects).containsKey("basira-audit-anchor/anchors/" + d.getYear() + "/" + d + ".json");
        CLOCK.set(null);

        String auditor = platformToken("P-AUD", "SEC_AUDITOR");
        Map<String, Object> range = Map.of("from", day.toString(), "to", day.plus(Duration.ofDays(1)).toString());
        JsonNode v = data(post("/verifications"), auditor, range);
        assertThat(v.path("result").asText()).as(v.toString()).isEqualTo("PASS");
        assertThat(v.path("anchors").asInt()).isEqualTo(1);
        assertThat(data(get("/anchors"), auditor, null).get(0).path("day").asText()).isNotBlank();

        // 导出：按申请人的查看范围，CSV 防公式注入，清单签名
        Map<String, Object> req = new LinkedHashMap<>(range);
        req.put("service", "svc-export");
        req.put("format", "CSV");
        String exportId = data(post("/exports"), auditor, req).path("id").asText();
        call(post("/exports"), platformToken("P-SEC", "SEC_ADMIN"), req, 403);
        call(post("/exports"), token("U-AADM", "ORG-A", "ORG_ADMIN"), req, 403);
        maintenance.exports();
        JsonNode st = data(get("/exports/" + exportId), auditor, null);
        assertThat(st.path("status").asText()).as(st.toString()).isEqualTo("SUCCEEDED");
        assertThat(st.path("rows").asInt()).isEqualTo(5);
        assertThat(st.path("download_url").asText()).contains("X-Amz-Signature");
        // 只有申请人能取下载地址
        call(get("/exports/" + exportId), platformToken("P-AUD2", "SEC_AUDITOR"), null, 404);

        byte[] file = STUB.objects.get("basira-audit-export/exports/" + exportId + "/records.csv");
        String csv = new String(file, StandardCharsets.UTF_8);
        assertThat(csv.lines().count()).isEqualTo(6);
        assertThat(csv).contains("\"'=HYPERLINK(\"\"http://x\"\")\"");
        assertThat(Digests.sha256Hex(file)).isEqualTo(st.path("file_sha256").asText());
        JsonNode manifest = json.readTree(STUB.objects.get("basira-audit-export/exports/" + exportId + "/manifest.json"));
        assertThat(signer.verify(manifest.path("key_id").asText(), manifest.path("manifest").asText(),
                manifest.path("signature").asText())).isTrue();
        assertThat(json.readTree(manifest.path("manifest").asText()).path("rows").asInt()).isEqualTo(5);

        // 篡改锚点签名 → 校验失败
        admin.update("UPDATE au_anchor SET payload = replace(payload, '\"seq\":', '\"seq\": ') WHERE day = ?", java.sql.Date.valueOf(d));
        JsonNode bad = data(post("/verifications"), auditor, range);
        assertThat(bad.path("result").asText()).isEqualTo("FAIL");
        assertThat(bad.path("problems").toString()).contains("BAD_SIGNATURE");

        // 申请导出、取下载地址都写安全级别的审计记录
        pump();
        assertThat(admin.queryForList("SELECT action FROM au_record WHERE object_id = ? AND level = 'SECURITY'", String.class,
                exportId)).contains("audit.log:export", "audit.log:export-download");
    }

    // ------------------------------------------------------------------ 辅助

    /** 把本服务 outbox 中的审计事件送回写入器（链 9），模拟经 Kafka 回到本服务。 */
    int pump() {
        List<Map<String, Object>> rows = admin.queryForList(
                "SELECT id, payload::text AS p FROM sdk_outbox WHERE topic = 'audit.events' AND status = 'PENDING' ORDER BY id");
        for (Map<String, Object> r : rows) {
            assertThat(writer.write(9, ((String) r.get("p")).getBytes(StandardCharsets.UTF_8)))
                    .isNotEqualTo(AuditWriter.Result.MALFORMED);
            admin.update("UPDATE sdk_outbox SET status = 'SENT' WHERE id = ?", r.get("id"));
        }
        return rows.size();
    }

    // ------------------------------------------------------------------ 归档（第 7 章）

    @Test
    void archiveExportsVerifiesLocksDropsAndRestores() throws Exception {
        java.time.YearMonth ym = java.time.YearMonth.now(ZoneOffset.UTC).minusMonths(14);
        Instant monthStart = ym.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        String part = "au_record_" + ym.format(java.time.format.DateTimeFormatter.ofPattern("yyyyMM"));
        String owner = TestPostgres.OWNER_USER;
        admin.execute("CREATE TABLE " + part + " PARTITION OF au_record FOR VALUES FROM ('" + ym.atDay(1) + "') TO ('"
                + ym.plusMonths(1).atDay(1) + "')");
        admin.execute("ALTER TABLE " + part + " OWNER TO " + owner);
        // 同一条链：3 条在归档月份，2 条在今天
        for (int i = 1; i <= 3; i++) {
            CLOCK.set(monthStart.plus(Duration.ofDays(2)).plusSeconds(i));
            assertThat(writer.write(61, bytes(event("svc-arch/aaaa", i, "U-9", "ORG-A", "data.asset:create",
                    monthStart.plus(Duration.ofDays(2)).plusSeconds(i))))).isEqualTo(AuditWriter.Result.STORED);
        }
        Instant today = TODAY.plus(Duration.ofHours(1));
        for (int i = 4; i <= 5; i++) {
            CLOCK.set(today.plusSeconds(i));
            writer.write(61, bytes(event("svc-arch/aaaa", i, "U-9", "ORG-A", "data.asset:create", today.plusSeconds(i))));
        }
        CLOCK.set(null);
        String auditor = platformToken("P-AUD", "SEC_AUDITOR");
        call(get("/archives"), platformToken("P-SYS", "SYS_ADMIN"), null, 403);
        JsonNode list = data(get("/archives"), auditor, null);
        assertThat(list.path("due").toString()).contains(ym.toString());

        JsonNode run = data(post("/archives/run"), auditor, null);
        JsonNode mine = null;
        for (JsonNode r : run) {
            if (r.path("month").asText().startsWith(ym.toString())) {
                mine = r;
            }
        }
        assertThat(mine).as(run.toString()).isNotNull();
        assertThat(mine.path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(mine.path("partition_dropped").asBoolean()).isTrue();
        assertThat(admin.queryForObject("SELECT count(*) FROM pg_class WHERE relname = ?", Integer.class, part)).isZero();
        assertThat(admin.queryForObject("SELECT count(*) FROM au_archived_seq WHERE chain_id = 61", Integer.class)).isEqualTo(3);
        String key = "basira-audit-archive/archive/" + ym.getYear() + "/" + part + ".jsonl.gz";
        assertThat(STUB.objects).containsKey(key);
        assertThat(STUB.locks.get(key)).startsWith("COMPLIANCE " + (java.time.Year.now(ZoneOffset.UTC).getValue() + 3));
        assertThat(STUB.objects).containsKey("basira-audit-archive/archive/" + ym.getYear() + "/" + part + ".manifest.json");

        // 在线校验：已归档的序号用归档索引衔接，不算缺失
        Map<String, Object> range = Map.of("from", TODAY.toString(), "to", TODAY.plus(Duration.ofDays(1)).toString());
        assertThat(data(post("/verifications"), auditor, range).path("result").asText()).isEqualTo("PASS");

        // 恢复查看
        JsonNode restored = data(post("/archives/" + ym + "/restore"), auditor, null);
        assertThat(restored.path("rows").asInt()).isEqualTo(3);
        assertThat(restored.path("verified").asBoolean()).isTrue();
        JsonNode records = data(get("/archives/" + ym + "/records?actor_id=U-9"), auditor, null);
        assertThat(records).hasSize(3);
        assertThat(data(get("/archives/" + ym + "/records"), platformToken("U-9", "SEC_AUDITOR"), null)).isEmpty();

        // 篡改归档文件：恢复失败
        byte[] original = STUB.objects.get(key);
        byte[] tampered = original.clone();
        tampered[tampered.length / 2] ^= 1;
        STUB.objects.put(key, tampered);
        assertThat(call(post("/archives/" + ym + "/restore"), auditor, null, 409).path("code").asText())
                .isEqualTo("AUDIT-STATE-0002");
        STUB.objects.put(key, original);

        // 在线保留期内的分区不能删除（数据库函数兜底）
        java.time.YearMonth recent = java.time.YearMonth.now(ZoneOffset.UTC).minusMonths(1);
        assertThatThrownBy(() -> orgScope.run(Orgs.PLATFORM, () -> jdbc.queryForObject(
                "SELECT au_drop_archived_partition(?, 12)", Boolean.class, java.sql.Date.valueOf(recent.atDay(1)))))
                .hasMessageContaining("online retention");
        assertThatThrownBy(() -> orgScope.run(Orgs.PLATFORM, () -> jdbc.queryForObject(
                "SELECT au_drop_archived_partition(?, 1)", Boolean.class, java.sql.Date.valueOf(recent.atDay(1)))))
                .hasMessageContaining("at least 12");
    }

    void bypass(String sql) {
        admin.execute((ConnectionCallback<Void>) c -> {
            try (Statement s = c.createStatement()) {
                s.execute("SET session_replication_role = replica");
                s.execute(sql);
                s.execute("SET session_replication_role = DEFAULT");
            }
            return null;
        });
    }

    List<String> alertRules() {
        return admin.queryForList("SELECT rule_code FROM au_security_alert", String.class);
    }

    List<String> alertSubjects(String rule) {
        return admin.queryForList("SELECT subject::text FROM au_security_alert WHERE rule_code = ?", String.class, rule);
    }

    static List<String> actors(JsonNode page) {
        List<String> out = new ArrayList<>();
        page.path("items").forEach(i -> out.add(i.path("actor_id").asText()));
        return out;
    }

    static Map<String, Object> event(String instance, long seq, String actorId, String actorOrg, String action, Instant at) {
        Map<String, Object> actor = new LinkedHashMap<>();
        actor.put("type", "USER");
        actor.put("id", actorId);
        actor.put("org_id", actorOrg);
        actor.put("roles", List.of(actorOrg + ":MEMBER"));
        actor.put("ip", "10.1.1.1");
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("audit_id", "AU-" + IDS.incrementAndGet() + "-" + System.nanoTime());
        e.put("occurred_at", at.toString());
        e.put("service", instance.substring(0, instance.indexOf('/')));
        e.put("producer_instance", instance);
        e.put("producer_seq", seq);
        e.put("trace_id", "TR-" + IDS.incrementAndGet());
        e.put("actor", actor);
        e.put("org_id", actorOrg);
        e.put("action", action);
        e.put("object", Map.of("type", "thing", "id", "OBJ-" + seq));
        e.put("outcome", "SUCCESS");
        e.put("level", "NORMAL");
        return e;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> platformEvent(String instance, long seq, String actorId, String role, String org, String action,
                                             Instant at) {
        Map<String, Object> e = event(instance, seq, actorId, "PLATFORM", action, at);
        ((Map<String, Object>) e.get("actor")).put("roles", List.of("ROLE-" + role));
        e.put("org_id", org);
        return e;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> login(String instance, long seq, String actorId, String account, String ip, String outcome,
                                     Instant at) {
        Map<String, Object> e = event(instance, seq, actorId, "PLATFORM", "iam.auth.login", at);
        Map<String, Object> actor = (Map<String, Object>) e.get("actor");
        actor.put("roles", List.of());
        actor.put("ip", ip);
        e.put("object", Map.of("type", "account", "id", account));
        e.put("outcome", outcome);
        e.put("level", "SECURITY");
        return e;
    }

    byte[] bytes(Object o) {
        try {
            return json.writeValueAsBytes(o);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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
        c.put("org_type", "TENANT");
        c.put("roles", List.of(org + ":" + role));
        c.put("authz_ver", 1);
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plusSeconds(7200)));
        return new TokenSigner(KEY).sign(c);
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
