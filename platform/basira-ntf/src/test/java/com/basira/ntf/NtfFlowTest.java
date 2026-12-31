package com.basira.ntf;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.basira.ntf.event.EventIntake;
import com.basira.ntf.push.BusMessage;
import com.basira.ntf.push.PushBus;
import com.basira.ntf.reconcile.Reconciler;
import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.security.SessionRevocationChecker;
import com.basira.sdk.security.SnapshotPermissionResolver;
import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.net.URI;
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
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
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
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * 端到端：真实启动服务，数据库以普通账号连接（行级安全生效），账号权限服务和业务服务由 {@link StubServices} 模拟。
 * 对应《通知交付服务详细设计》第 10 章。
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Import(NtfFlowTest.Beans.class)
class NtfFlowTest {

    static final String DB = TestPostgres.createDatabase("ntf");
    static final RSAKey KEY;
    static final StubServices STUB;
    static final MutableClock CLOCK = new MutableClock();
    static final Set<String> REVOKED = java.util.concurrent.ConcurrentHashMap.newKeySet();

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
            return REVOKED::contains;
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
        r.add("ntf.biz-uri", STUB::uri);
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired EventIntake intake;
    @Autowired JdbcTemplate jdbc;
    @Autowired PushBus bus;
    @Autowired Reconciler reconciler;
    @Autowired SnapshotPermissionResolver permissions;
    @LocalServerPort int port;

    final List<BusMessage> published = new CopyOnWriteArrayList<>();
    int seq;

    @BeforeAll
    void init() throws Exception {
        bus.subscribe(published::add);
        for (int i = 0; i < 100 && permissions.version() == 0; i++) {
            Thread.sleep(100);
        }
        assertThat(permissions.version()).isEqualTo(1);
    }

    @BeforeEach
    void reset() {
        published.clear();
        REVOKED.clear();
        STUB.bizCalls.clear();
    }

    @AfterAll
    void stop() {
        STUB.server.stop(0);
    }

    // ---------- 工具 ----------

    static String token(String accountId, Duration ttl) {
        StubServices.Account a = StubServices.ACCOUNTS.stream().filter(x -> x.id().equals(accountId)).findFirst().orElseThrow();
        Instant now = CLOCK.instant();
        Map<String, Object> c = new HashMap<>();
        c.put("iss", "basira-iam");
        c.put("sub", a.id());
        c.put("jti", "J-" + System.nanoTime());
        c.put("sid", "SES-" + a.id());
        boolean platform = "PLATFORM".equals(a.orgId());
        c.put("acct_type", platform ? "PLATFORM" : "ORG");
        c.put("org_id", a.orgId());
        c.put("org_type", platform ? "PLATFORM" : "TENANT");
        c.put("roles", a.roles().stream().map(r -> platform ? "ROLE-" + r : a.orgId() + ":" + r).toList());
        c.put("authz_ver", 1);
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plus(ttl)));
        return new TokenSigner(KEY).sign(c);
    }

    static String token(String accountId) {
        return token(accountId, Duration.ofHours(2));
    }

    boolean event(String type, String org, Map<String, Object> data) {
        return event("EVT-" + (++seq) + "-" + System.nanoTime(), type, org, data);
    }

    boolean event(String eventId, String type, String org, Map<String, Object> data) {
        Map<String, Object> env = new LinkedHashMap<>();
        env.put("event_id", eventId);
        env.put("type", type);
        env.put("schema_version", 1);
        env.put("occurred_at", CLOCK.instant().toString());
        env.put("producer", "basira-biz");
        env.put("org_id", org);
        env.put("data", data);
        try {
            return intake.handle(Map.of("event_id", eventId, "org_id", org, "actor_type", "SERVICE",
                    "actor_id", "svc:basira-biz"), json.writeValueAsString(env));
        } catch (Exception e) {
            throw e instanceof RuntimeException re ? re : new IllegalStateException(e);
        }
    }

    JsonNode call(MockHttpServletRequestBuilder req, String token, Object body, int status) throws Exception {
        return call(req, token, body, status, null);
    }

    JsonNode call(MockHttpServletRequestBuilder req, String token, Object body, int status, String lang) throws Exception {
        req.header("Authorization", "Bearer " + token).header("Idempotency-Key", "K-" + System.nanoTime());
        if (lang != null) {
            req.header("Accept-Language", lang);
        }
        if (body != null) {
            req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body));
        }
        MvcResult r = mvc.perform(req).andReturn();
        assertThat(r.getResponse().getStatus()).as(r.getResponse().getContentAsString()).isEqualTo(status);
        String s = r.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        return s.isEmpty() ? null : json.readTree(s);
    }

    JsonNode data(MockHttpServletRequestBuilder req, String token) throws Exception {
        return call(req, token, null, 200).path("data");
    }

    List<String> pushedTo(String accountId, String type) {
        List<String> out = new ArrayList<>();
        for (BusMessage m : published) {
            if ("PUSH".equals(m.kind())) {
                m.pushes().stream().filter(t -> t.accountId().equals(accountId) && type.equals(t.payload().get("type")))
                        .forEach(t -> out.add(String.valueOf(t.payload().getOrDefault("title", t.payload()))));
            }
        }
        return out;
    }

    static Map<String, Object> taskData(String taskId, int version, String approvalId, List<String> candidates) {
        return Map.of("task_id", taskId, "task_version", version, "approval_id", approvalId, "biz_type", "report",
                "title", "周报" + taskId, "submitter_name", "王某", "candidates", candidates);
    }

    List<String> todoStatus(String taskId) {
        // 测试直接以超级用户查看，确认真实数据
        return new JdbcTemplate(TestPostgres.adminDataSource(DB)).queryForList(
                "SELECT account_id || ':' || status || ':' || done_by_me FROM ntf_todo WHERE task_id = ? ORDER BY account_id",
                String.class, taskId);
    }

    // ---------- 待办 ----------

    @Test
    void todosFollowApprovalEventsInAnyOrder() throws Exception {
        String created = "EVT-T1-created";
        assertThat(event(created, "approval.task-created", "ORG-A",
                taskData("T1", 1, "APV-1", List.of("A-M1", "A-M2", "B-M1")))).isTrue();
        assertThat(event(created, "approval.task-created", "ORG-A", taskData("T1", 1, "APV-1", List.of("A-M1")))).isFalse();
        // 其他组织的候选人被丢弃
        assertThat(todoStatus("T1")).containsExactly("A-M1:OPEN:false", "A-M2:OPEN:false");
        assertThat(pushedTo("A-M1", "notification")).containsExactly("王某 提交了《周报T1》，请审批");
        assertThat(pushedTo("A-M1", "counter")).isNotEmpty();

        event("approval.task-completed", "ORG-A", Map.of("task_id", "T1", "task_version", 2, "completed_by", "A-M2"));
        assertThat(todoStatus("T1")).containsExactly("A-M1:DONE:false", "A-M2:DONE:true");
        // 旧版本的事件被丢弃
        event("approval.task-reassigned", "ORG-A", taskData("T1", 2, "APV-1", List.of("A-M1")));
        assertThat(todoStatus("T1")).containsExactly("A-M1:DONE:false", "A-M2:DONE:true");

        // 关闭事件先于创建事件到达
        event("approval.task-completed", "ORG-A", Map.of("task_id", "T2", "task_version", 2, "completed_by", "A-M1"));
        event("approval.task-created", "ORG-A", taskData("T2", 1, "APV-2", List.of("A-M1")));
        assertThat(todoStatus("T2")).isEmpty();

        // 转办：原候选人的待办失效，新候选人获得待办
        event("approval.task-created", "ORG-A", taskData("T3", 1, "APV-3", List.of("A-M1")));
        event("approval.task-reassigned", "ORG-A", taskData("T3", 2, "APV-3", List.of("A-M2")));
        assertThat(todoStatus("T3")).containsExactly("A-M1:VOID:false", "A-M2:OPEN:false");

        // 审批结束：未处理的待办失效，之后迟到的创建事件忽略
        event("approval.finished", "ORG-A", Map.of("approval_id", "APV-3", "outcome", "REJECTED",
                "submitter_id", "A-REV", "title", "周报T3"));
        assertThat(todoStatus("T3")).containsExactly("A-M1:VOID:false", "A-M2:VOID:false");
        event("approval.task-created", "ORG-A", taskData("T4", 1, "APV-3", List.of("A-M1")));
        assertThat(todoStatus("T4")).isEmpty();
        assertThat(pushedTo("A-REV", "notification")).containsExactly("《周报T3》未通过审批");

        // 审批通过但执行失败（评审 Z26）：提交人和审批人都收到
        event("approval.effect-failed", "ORG-A", Map.of("approval_id", "APV-3", "title", "合并 X", "submitter_id", "A-REV",
                "approvers", List.of("A-M2"), "error", "DATA-CONFLICT-0001"));
        assertThat(pushedTo("A-REV", "notification")).contains("《合并 X》已审批通过，但没有执行成功");
        assertThat(pushedTo("A-M2", "notification")).contains("《合并 X》已审批通过，但没有执行成功");

        JsonNode list = data(get("/todos").param("status", "OPEN"), token("A-M2"));
        assertThat(list.findValuesAsText("task_id")).doesNotContain("T1", "T3");
        assertThat(data(get("/todos"), token("A-M2")).findValuesAsText("task_id")).contains("T1", "T3");
        // 其他组织看不到
        assertThat(data(get("/todos"), token("B-M1"))).isEmpty();
    }

    // ---------- 消息 ----------

    @Test
    void messagesAreRenderedInTheReadersLanguageAndIsolatedByOrg() throws Exception {
        call(put("/me/preferences"), token("A-M2"), Map.of("locale", "en"), 200);
        event("biz.alert.created", "ORG-A", Map.of("alert_id", "ALT-1", "title", "Convoy", "level", "medium",
                "recipients", List.of(Map.of("kind", "ACCOUNT", "account_id", "A-M2"),
                        Map.of("kind", "ROLE", "org_id", "ORG-B", "role_code", "MEMBER"))));
        assertThat(pushedTo("A-M2", "notification")).containsExactly("New alert: Convoy");
        assertThat(pushedTo("B-M1", "notification")).isEmpty(); // 规则中其他组织的角色被丢弃

        JsonNode msgs = data(get("/messages").param("unread", "true"), token("A-M2"));
        JsonNode alert = null;
        for (JsonNode m : msgs) {
            if ("alert_new".equals(m.path("category").asText())) {
                alert = m;
            }
        }
        assertThat(alert).isNotNull();
        assertThat(alert.path("title").asText()).isEqualTo("New alert: Convoy");
        assertThat(alert.path("target").path("id").asText()).isEqualTo("ALT-1");
        long unread = data(get("/counters"), token("A-M2")).path("unread").asLong();
        call(post("/messages/" + alert.path("id").asText() + "/read"), token("A-M2"), null, 200);
        assertThat(data(get("/counters"), token("A-M2")).path("unread").asLong()).isEqualTo(unread - 1);
        call(post("/messages:read-all"), token("A-M2"), null, 200);
        assertThat(data(get("/counters"), token("A-M2")).path("unread").asLong()).isZero();

        // 别人的消息不能标记；其他组织的用户既看不到也标记不了
        call(post("/messages/" + alert.path("id").asText() + "/read"), token("A-M1"), null, 404);
        call(post("/messages/" + alert.path("id").asText() + "/read"), token("B-M1"), null, 404);
        assertThat(data(get("/messages"), token("B-M1")).findValuesAsText("category")).doesNotContain("alert_new");
    }

    @Test
    void assessmentExpiryNotifiesTheAuthor() throws Exception {
        event("data.assessment.expiring", "ORG-A", Map.of("assessment_id", "ASM-EXP1", "title", "航线", "author_id", "A-M1",
                "valid_until", "2027-03-01T00:00:00Z"));
        event("data.assessment.expired", "ORG-A", Map.of("assessment_id", "ASM-EXP2", "title", "船东", "author_id", "A-M1",
                "valid_until", "2026-12-01T00:00:00Z"));
        assertThat(data(get("/messages"), token("A-M1")).findValuesAsText("title"))
                .contains("研判结论《航线》将于 2027-03-01 到期，请复核", "研判结论《船东》已到期，状态已改为“过期”");
        assertThat(data(get("/messages"), token("A-M2")).findValuesAsText("title")).noneMatch(t -> t.contains("航线"));
    }

    @Test
    void preferencesControlPushButNotStorage() throws Exception {
        // 22:00-07:00 免打扰（以 UTC 计），当前时间设为 23:00
        CLOCK.set(Instant.parse("2026-12-15T23:00:00Z"));
        try {
            call(put("/me/preferences"), token("A-M1"), Map.of("locale", "zh", "muted", List.of("task_done"),
                    "quiet_hours", Map.of("start", "22:00", "end", "07:00", "zone", "UTC")), 200);
            call(put("/me/preferences"), token("A-M1"), Map.of("muted", List.of("approval_todo")), 400);
            call(put("/me/preferences"), token("A-M1"), Map.of("locale", "fr"), 400);

            event("task.status-changed", "ORG-A", Map.of("task_id", "TSK-9", "status", "SUCCEEDED", "title", "导入",
                    "created_by", "A-M1"));
            event("biz.alert.created", "ORG-A", Map.of("alert_id", "ALT-2", "title", "普通", "level", "medium",
                    "recipients", List.of(Map.of("kind", "ACCOUNT", "account_id", "A-M1"))));
            event("biz.alert.created", "ORG-A", Map.of("alert_id", "ALT-3", "title", "紧急", "level", "critical",
                    "recipients", List.of(Map.of("kind", "ACCOUNT", "account_id", "A-M1"))));
            // 关闭的类型、免打扰时段内的普通级别不推送；紧急告警始终推送
            assertThat(pushedTo("A-M1", "notification")).containsExactly("新告警：紧急");
            // 都保存在消息列表中
            assertThat(data(get("/messages"), token("A-M1")).findValuesAsText("title"))
                    .contains("任务“导入”已完成", "新告警：普通", "新告警：紧急");
        } finally {
            CLOCK.set(null);
            call(put("/me/preferences"), token("A-M1"), Map.of("locale", "zh"), 200);
        }
    }

    /** 评审 Z51、Z52：告警升级送达升级对象，重新打开、被接手通知相关的人，操作人本人不收；超时最后一次通知组织管理员。 */
    @Test
    void alertStatusChangesReachTheRightPeople() throws Exception {
        call(put("/me/preferences"), token("A-M2"), Map.of("locale", "en"), 200);
        event("biz.alert.status-changed", "ORG-A", Map.of("alert_id", "ALT-E", "title", "车队", "from", "INVESTIGATING",
                "to", "ESCALATED", "actor_id", "A-M1", "assignee_id", "A-M1", "previous_assignee_id", "A-M1",
                "escalated_to", "REVIEWER", "level", "high"));
        assertThat(pushedTo("A-REV", "notification")).containsExactly("告警《车队》已升级给你处理");
        assertThat(pushedTo("A-M1", "notification")).isEmpty();
        assertThat(published.stream().filter(m -> "TOPIC".equals(m.kind()) && "alerts".equals(m.topic()))
                .map(m -> m.payload().get("type") + ":" + m.payload().get("status"))).containsExactly("alert.status:ESCALATED");

        published.clear();
        event("biz.alert.status-changed", "ORG-A", Map.of("alert_id", "ALT-E", "title", "车队", "from", "ESCALATED",
                "to", "INVESTIGATING", "actor_id", "A-REV", "assignee_id", "A-REV", "previous_assignee_id", "A-M1", "level", "high"));
        assertThat(pushedTo("A-M1", "notification")).containsExactly("你处理的告警《车队》已由他人接手");
        assertThat(pushedTo("A-REV", "notification")).isEmpty();

        published.clear();
        event("biz.alert.status-changed", "ORG-A", Map.of("alert_id", "ALT-E", "title", "车队", "from", "CLOSED",
                "to", "REOPENED", "actor_id", "A-REV", "assignee_id", "A-M2", "previous_assignee_id", "A-M2", "level", "medium"));
        assertThat(pushedTo("A-M2", "notification")).containsExactly("Alert \"车队\" has been reopened");
        assertThat(pushedTo("A-REV", "notification")).isEmpty();

        // 普通的认领：只推送状态，不发消息
        published.clear();
        event("biz.alert.status-changed", "ORG-A", Map.of("alert_id", "ALT-F", "title", "普通", "from", "NEW",
                "to", "ACKNOWLEDGED", "actor_id", "A-M1", "assignee_id", "A-M1", "level", "low"));
        assertThat(published.stream().filter(m -> "PUSH".equals(m.kind()))
                .flatMap(m -> m.pushes().stream()).filter(t -> "notification".equals(t.payload().get("type")))).isEmpty();

        // 升级后超时，最后一次提醒：升级对象、处理人、组织管理员
        published.clear();
        event("biz.alert.sla-breached", "ORG-A", Map.of("alert_id", "ALT-E", "title", "车队", "level", "high", "stage", "ESCALATED",
                "escalated_to", "REVIEWER", "assignee_id", "A-M1", "reminder", 3, "final", true));
        assertThat(pushedTo("A-REV", "notification")).containsExactly("告警《车队》处理超时");
        assertThat(pushedTo("A-M1", "notification")).containsExactly("告警《车队》处理超时");
        assertThat(pushedTo("A-ADMIN", "notification")).containsExactly("告警《车队》处理超时");
    }

    @Test
    void platformMessagesGoToPlatformRolesOnly() throws Exception {
        event("me.quota.exhausted", "ORG-B", Map.of("org_name", "乙组织"));
        assertThat(pushedTo("B-ADMIN", "notification")).containsExactly("组织 乙组织 的模型配额已用尽");
        assertThat(pushedTo("P-SYS", "notification")).containsExactly("组织 乙组织 的模型配额已用尽");
        assertThat(data(get("/messages"), token("P-SYS")).findValuesAsText("category")).contains("quota_exhausted");
        // 组织用户没有平台消息
        event("audit.alert", "PLATFORM", Map.of("alert_id", "SA-1", "title", "异常登录", "severity", "critical"));
        assertThat(pushedTo("P-SEC", "notification")).containsExactly("安全告警：异常登录");
        assertThat(pushedTo("P-SYS", "notification")).contains("安全告警：异常登录");
        assertThat(pushedTo("A-ADMIN", "notification")).isEmpty();
    }

    /** 运维告警（评审 Z58）：Alertmanager webhook → 系统管理员的平台消息；同一次告警只发一条；令牌错误拒绝。 */
    @Test
    void opsAlertsReachSystemAdminsOnce() throws Exception {
        String body = """
                {"alerts": [{"status": "firing", "fingerprint": "abc123", "startsAt": "2026-12-26T01:00:00Z",
                  "labels": {"alertname": "OutboxBacklog", "severity": "warning"},
                  "annotations": {"summary": "basira-biz 有事件超过 15 分钟未发出"}}]}""";
        mvc.perform(post("/internal/ops-alerts").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        mvc.perform(post("/internal/ops-alerts").header("Authorization", "Bearer wrong").contentType(MediaType.APPLICATION_JSON)
                .content(body)).andExpect(status().isUnauthorized());
        for (int i = 0; i < 2; i++) {
            mvc.perform(post("/internal/ops-alerts").header("Authorization", "Bearer test-ops-token")
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andExpect(status().isOk());
        }
        assertThat(pushedTo("P-SYS", "notification")).containsOnlyOnce("运维告警：basira-biz 有事件超过 15 分钟未发出");
        assertThat(pushedTo("P-SEC", "notification")).doesNotContain("运维告警：basira-biz 有事件超过 15 分钟未发出");
    }

    @Test
    void templatesCanBeOverriddenBySystemAdmin() throws Exception {
        call(put("/admin/templates"), token("A-ADMIN"), Map.of("category", "upload_rejected", "locale", "zh",
                "title", "x"), 403);
        call(put("/admin/templates"), token("P-SYS"), Map.of("category", "upload_rejected", "locale", "zh",
                "title", "文件 {file_name} 被拒收"), 200);
        event("source.upload.rejected", "ORG-A", Map.of("upload_id", "UP-1", "file_name", "a.mp3", "uploader_id", "A-M1"));
        assertThat(pushedTo("A-M1", "notification")).containsExactly("文件 a.mp3 被拒收");
        call(put("/admin/templates"), token("P-SYS"), Map.of("category", "upload_rejected", "locale", "zh"), 200);
        JsonNode all = data(get("/admin/templates"), token("P-SYS"));
        assertThat(all.size()).isEqualTo(com.basira.ntf.domain.Category.values().length * 3);
    }

    // ---------- 报告交付 ----------

    @Test
    void reportDeliveryAndReceipts() throws Exception {
        event("biz.report.published", "ORG-A", Map.of("report_id", "RPT-1", "title", "月报", "author_id", "A-REV",
                "require_ack", true, "recipients", List.of(Map.of("kind", "ROLE", "org_id", "ORG-A", "role_code", "MEMBER"))));
        JsonNode stats = data(get("/deliveries").param("report_id", "RPT-1"), token("A-REV"));
        assertThat(stats.path("counts").path("delivered").asInt()).isEqualTo(2);
        String mine = null;
        for (JsonNode d : stats.path("deliveries")) {
            if ("A-M1".equals(d.path("account_id").asText())) {
                mine = d.path("id").asText();
            }
        }
        call(get("/deliveries").param("report_id", "RPT-1"), token("A-M1"), null, 403); // 成员不能看回执
        // 接收人按报告找到本人的交付记录（第 2 批实测第 19 项）；没有交付给本人时为空
        JsonNode own = data(get("/deliveries/mine").param("report_id", "RPT-1"), token("A-M1"));
        assertThat(own.path("id").asText()).isEqualTo(mine);
        assertThat(own.path("require_ack").asBoolean()).isTrue();
        assertThat(data(get("/deliveries/mine").param("report_id", "RPT-1"), token("A-ADMIN")).isNull()).isTrue();
        call(post("/deliveries/" + mine + "/read"), token("A-M2"), null, 404);           // 不是自己的
        assertThat(call(post("/deliveries/" + mine + "/read"), token("A-M1"), null, 200).path("data").path("status").asText())
                .isEqualTo("READ");
        assertThat(call(post("/deliveries/" + mine + "/ack"), token("A-M1"), null, 200).path("data").path("status").asText())
                .isEqualTo("ACKNOWLEDGED");
        call(get("/deliveries").param("report_id", "RPT-1"), token("B-ADMIN"), null, 404); // 其他组织看不到

        event("biz.report.revoked", "ORG-A", Map.of("report_id", "RPT-1"));
        assertThat(pushedTo("A-M1", "notification")).contains("报告《月报》已撤销");
        call(post("/deliveries/" + mine + "/read"), token("A-M1"), null, 409);
        assertThat(data(get("/deliveries").param("report_id", "RPT-1"), token("A-REV")).path("counts").path("revoked").asInt())
                .isEqualTo(2);
    }

    /** 阶段 2（评审 R8 §4 第 6 条，事件顺序）：撤销先于签发到达时，签发不再分发。 */
    @Test
    void revocationArrivingBeforePublicationStopsDelivery() throws Exception {
        event("biz.report.revoked", "ORG-A", Map.of("report_id", "RPT-OOO"));
        event("biz.report.published", "ORG-A", Map.of("report_id", "RPT-OOO", "title", "乱序", "author_id", "A-REV",
                "require_ack", false, "recipients", List.of(Map.of("kind", "ROLE", "org_id", "ORG-A", "role_code", "MEMBER"))));
        assertThat(new JdbcTemplate(TestPostgres.adminDataSource(DB)).queryForObject("SELECT count(*) FROM ntf_delivery WHERE report_id = 'RPT-OOO'", Integer.class)).isZero();
        assertThat(pushedTo("A-M1", "notification")).doesNotContain("乱序");
        // 跨组织批准也晚于撤销到达：不再授权
        event("biz.report.cross-org-approved", "ORG-A", Map.of("report_id", "RPT-OOO", "title", "乱序",
                "target_org_id", "ORG-B", "approval_id", "APV-OOO"));
        assertThat(new JdbcTemplate(TestPostgres.adminDataSource(DB)).queryForObject(
                "SELECT count(*) FROM ntf_cross_org_grant WHERE report_id = 'RPT-OOO'", Integer.class)).isZero();
    }

    // ---------- 跨组织交付 ----------

    @Test
    void crossOrgDeliveryIsTheOnlyWayToSeeAnotherOrgsReport() throws Exception {
        event("biz.report.published", "ORG-A", Map.of("report_id", "RPT-X", "title", "联合研判", "author_id", "A-REV",
                "require_ack", false, "recipients", List.of(Map.of("kind", "ACCOUNT", "account_id", "A-M1"))));
        event("biz.report.cross-org-approved", "ORG-A", Map.of("report_id", "RPT-X", "title", "联合研判",
                "target_org_id", "ORG-B", "approval_id", "APV-X"));
        assertThat(pushedTo("B-ADMIN", "notification")).containsExactly("收到来自其他组织的报告《联合研判》");
        String grant = data(get("/grants").param("direction", "in"), token("B-ADMIN")).get(0).path("id").asText();
        assertThat(data(get("/grants").param("direction", "out"), token("A-REV")).findValuesAsText("id")).contains(grant);
        assertThat(data(get("/grants").param("direction", "in"), token("B-M1"))).isEmpty(); // 还不是接收人

        // 只能指定本组织的接收人
        call(post("/grants/" + grant + "/recipients"), token("B-ADMIN"), Map.of("account_ids", List.of("A-M1")), 400);
        call(post("/grants/" + grant + "/recipients"), token("B-M1"), Map.of("account_ids", List.of("B-M1")), 403);
        call(post("/grants/" + grant + "/recipients"), token("B-ADMIN"), Map.of("account_ids", List.of("B-M1")), 200);
        assertThat(pushedTo("B-M1", "notification")).containsExactly("您收到一份外部报告《联合研判》");
        assertThat(data(get("/grants").param("direction", "in"), token("B-M1")).findValuesAsText("id")).containsExactly(grant);

        // 接收人查看：经本服务取快照，带服务令牌和来源组织
        JsonNode view = data(get("/grants/" + grant + "/report"), token("B-M1"));
        assertThat(view.path("snapshot").path("title").asText()).isEqualTo("联合研判报告");
        assertThat(view.path("watermark").asText()).contains("乙成员一", "E201", "ORG-B");
        StubServices.Call c = STUB.bizCalls.get(0);
        assertThat(c.path()).startsWith("/internal/reports/RPT-X/snapshot?grant_id=" + grant);
        assertThat(c.headers()).containsEntry("x-basira-org-id", "ORG-A").containsEntry("authorization", "Bearer svc-token");
        // 每次访问都有审计，组织记为来源组织
        assertThat(new JdbcTemplate(TestPostgres.adminDataSource(DB)).queryForList(
                "SELECT payload->>'org_id' FROM sdk_outbox WHERE payload->>'action' = 'ntf.grant:view-report' "
                        + "AND payload->'changes'->'grant_id'->>0 = ?", String.class, grant))
                .containsExactly("ORG-A");

        // PDF 每页都有水印（未配置字体时为工号、组织、时间）
        MvcResult pdf = mvc.perform(get("/grants/" + grant + "/report.pdf").header("Authorization", "Bearer " + token("B-M1")))
                .andReturn();
        assertThat(pdf.getResponse().getContentType()).isEqualTo("application/pdf");
        try (var doc = Loader.loadPDF(pdf.getResponse().getContentAsByteArray())) {
            assertThat(doc.getNumberOfPages()).isEqualTo(2);
            for (int p = 1; p <= 2; p++) {
                PDFTextStripper s = new PDFTextStripper();
                s.setStartPage(p);
                s.setEndPage(p);
                // 水印是旋转的，提取出的文字会被拆成多行
                assertThat(s.getText(doc).replaceAll("\\R", "")).contains("Report page " + p, "E201 | ORG-B");
            }
        }

        // 不是接收人、来源组织的用户都不能经此查看
        call(get("/grants/" + grant + "/report"), token("B-M2"), null, 403);
        // 评审 Z30：组织管理员能指定接收人，但自己不是接收人时不能阅读
        call(get("/grants/" + grant + "/report"), token("B-ADMIN"), null, 403);
        call(get("/grants/" + grant + "/report"), token("A-M1"), null, 404);
        // 目标组织看不到来源组织的报告和回执；来源组织能看到目标组织的回执
        call(get("/deliveries").param("report_id", "RPT-X"), token("B-ADMIN"), null, 404);
        assertThat(data(get("/deliveries").param("report_id", "RPT-X"), token("A-REV")).path("deliveries")
                .findValuesAsText("account_id")).containsExactlyInAnyOrder("A-M1", "B-M1");

        // 业务服务反查授权：只接受业务服务的服务令牌
        assertThat(internalCheck(grant, "RPT-X", "svc:basira-biz").path("data").path("valid").asBoolean()).isTrue();
        assertThat(internalCheck(grant, "RPT-OTHER", "svc:basira-biz").path("data").path("valid").asBoolean()).isFalse();
        assertThat(internalCheck(grant, "RPT-X", "svc:basira-data").path("code").asText()).isEqualTo("IAM-PERM-0001");

        // 来源组织撤销后立即不可查看
        call(post("/grants/" + grant + "/revoke"), token("B-ADMIN"), Map.of("reason", "x"), 404);
        call(post("/grants/" + grant + "/revoke"), token("A-REV"), Map.of("reason", "误发"), 200);
        assertThat(pushedTo("B-M1", "notification")).contains("外部报告《联合研判》的查看授权已撤销");
        JsonNode err = call(get("/grants/" + grant + "/report"), token("B-M1"), null, 409, "en");
        assertThat(err.path("message").asText()).isEqualTo("The access grant has expired or been withdrawn.");
        assertThat(internalCheck(grant, "RPT-X", "svc:basira-biz").path("data").path("valid").asBoolean()).isFalse();
    }

    @Test
    void grantsExpireAndFollowReportRevocation() throws Exception {
        event("biz.report.cross-org-approved", "ORG-A", Map.of("report_id", "RPT-E", "title", "到期", "target_org_id",
                "ORG-B", "approval_id", "APV-E", "expires_at", CLOCK.instant().plusSeconds(60).toString(),
                "target_accounts", List.of("B-M2", "A-M1")));
        String grant = data(get("/grants").param("direction", "in"), token("B-M2")).get(0).path("id").asText();
        data(get("/grants/" + grant + "/report"), token("B-M2"));
        CLOCK.set(CLOCK.instant().plusSeconds(120));
        try {
            call(get("/grants/" + grant + "/report"), token("B-M2"), null, 409);
        } finally {
            CLOCK.set(null);
        }
        // 报告撤销时，授权一起撤销
        event("biz.report.cross-org-approved", "ORG-A", Map.of("report_id", "RPT-F", "title", "撤销",
                "target_org_id", "ORG-B", "approval_id", "APV-F", "target_accounts", List.of("B-M2")));
        String g2 = null;
        for (JsonNode g : data(get("/grants").param("direction", "in"), token("B-M2"))) {
            if ("RPT-F".equals(g.path("report_id").asText())) {
                g2 = g.path("id").asText();
            }
        }
        event("biz.report.revoked", "ORG-A", Map.of("report_id", "RPT-F"));
        call(get("/grants/" + g2 + "/report"), token("B-M2"), null, 409);
        // 授权不能指向来源组织自己、PUBLIC 或 PLATFORM（数据库约束）
        assertThatThrownBy(() -> event("biz.report.cross-org-approved", "ORG-A", Map.of("report_id", "RPT-G",
                "title", "x", "target_org_id", "ORG-A", "approval_id", "APV-G"))).isInstanceOf(RuntimeException.class);
    }

    JsonNode internalCheck(String grant, String report, String service) throws Exception {
        Map<String, Object> c = new HashMap<>();
        Instant now = CLOCK.instant();
        c.put("iss", "basira-iam");
        c.put("sub", service);
        c.put("jti", "J-" + System.nanoTime());
        c.put("acct_type", "SERVICE");
        c.put("org_id", "PLATFORM");
        c.put("org_type", "PLATFORM");
        c.put("svc_perms", List.of());
        c.put("iat", Date.from(now));
        c.put("exp", Date.from(now.plusSeconds(600)));
        MvcResult r = mvc.perform(get("/internal/grants/" + grant).param("report_id", report)
                .header("Authorization", "Bearer " + new TokenSigner(KEY).sign(c))
                .header("X-Basira-Org-Id", "ORG-A")).andReturn();
        return json.readTree(r.getResponse().getContentAsString());
    }

    // ---------- 对账 ----------

    @Test
    void reconciliationRepairsMissedEvents() throws Exception {
        event("approval.task-created", "ORG-B", taskData("R1", 1, "APV-R1", List.of("B-M1")));
        event("approval.task-created", "ORG-B", taskData("R2", 1, "APV-R2", List.of("B-M1")));
        // 业务服务：R1 已完成（完成事件丢失），R3 是新任务（创建事件丢失），R2 候选人变了
        STUB.openTasks.put("ORG-B", List.of(
                Map.of("task_id", "R2", "task_version", 1, "approval_id", "APV-R2", "title", "R2", "candidates", List.of("B-M2")),
                Map.of("task_id", "R3", "task_version", 1, "approval_id", "APV-R3", "title", "R3", "candidates", List.of("B-M1"))));
        CLOCK.set(CLOCK.instant().plus(Duration.ofMinutes(10)));
        Reconciler.Result r;
        try {
            r = reconciler.run("ORG-B");
        } finally {
            CLOCK.set(null);
        }
        assertThat(r.error()).isNull();
        assertThat(r.created()).isEqualTo(2);
        assertThat(r.closed()).isEqualTo(1);
        assertThat(todoStatus("R1")).containsExactly("B-M1:VOID:false");
        assertThat(todoStatus("R2")).containsExactly("B-M1:VOID:false", "B-M2:OPEN:false");
        assertThat(todoStatus("R3")).containsExactly("B-M1:OPEN:false");
        assertThat(STUB.bizCalls).anySatisfy(c -> assertThat(c.headers()).containsEntry("x-basira-org-id", "ORG-B"));
        assertThat(data(get("/admin/reconcile"), token("P-SYS")).get(0).path("org_id").asText()).isEqualTo("ORG-B");
        call(get("/admin/reconcile"), token("A-ADMIN"), null, 403);
        // 再对账一次没有差异
        assertThat(reconciler.run("ORG-B").created()).isZero();
    }

    // ---------- 数据库 ----------

    @Test
    void applicationAccountCannotBypassRowLevelSecurity() {
        // 应用账号不能直接访问分区（只能经父表，行级安全才生效），也不能建表
        String part = new JdbcTemplate(TestPostgres.adminDataSource(DB)).queryForObject(
                "SELECT c.relname FROM pg_inherits i JOIN pg_class c ON c.oid = i.inhrelid "
                        + "JOIN pg_class p ON p.oid = i.inhparent WHERE p.relname = 'ntf_message' LIMIT 1", String.class);
        JdbcTemplate app = new JdbcTemplate(TestPostgres.appDataSource(DB));
        assertThatThrownBy(() -> app.queryForList("SELECT * FROM " + part)).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.execute("CREATE TABLE x (id int)")).rootCause().hasMessageContaining("permission denied");
        // 没有组织上下文时什么都读不到
        assertThat(app.queryForObject("SELECT count(*) FROM ntf_todo", Long.class)).isZero();
        assertThat(app.queryForObject("SELECT count(*) FROM ntf_cross_org_grant", Long.class)).isZero();
        // 分区维护函数可以执行
        app.execute("SELECT ntf_maintain_partitions(3, 180)");
    }

    // ---------- WebSocket ----------

    static final class Client extends TextWebSocketHandler {
        final BlockingQueue<JsonNode> received = new LinkedBlockingQueue<>();
        volatile CloseStatus closed;
        private final ObjectMapper json = new ObjectMapper();

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
            received.add(json.readTree(message.getPayload()));
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            closed = status;
        }

        JsonNode next(String type) throws InterruptedException {
            long deadline = System.currentTimeMillis() + 10_000;
            while (System.currentTimeMillis() < deadline) {
                JsonNode n = received.poll(200, TimeUnit.MILLISECONDS);
                if (n != null && type.equals(n.path("type").asText())) {
                    return n;
                }
            }
            throw new AssertionError("No " + type + " message received");
        }

        void waitClosed() throws InterruptedException {
            for (int i = 0; i < 100 && closed == null; i++) {
                Thread.sleep(100);
            }
        }
    }

    WebSocketSession connect(Client client, String token) throws Exception {
        WebSocketHttpHeaders h = new WebSocketHttpHeaders();
        h.add("Authorization", "Bearer " + token);
        h.setSecWebSocketProtocol(List.of("basira.v1"));
        return new StandardWebSocketClient().execute(client, h, URI.create("ws://127.0.0.1:" + port + "/ws"))
                .get(10, TimeUnit.SECONDS);
    }

    @Test
    void webSocketPushesNotificationsAndSubscriptions() throws Exception {
        Client client = new Client();
        WebSocketSession s = connect(client, token("A-ADMIN"));
        assertThat(s.getAcceptedProtocol()).isEqualTo("basira.v1");
        client.next("counter");

        event("biz.alert.created", "ORG-A", Map.of("alert_id", "ALT-W", "title", "实时", "level", "high",
                "recipients", List.of(Map.of("kind", "ROLE", "org_id", "ORG-A", "role_code", "ORG_ADMIN"))));
        assertThat(client.next("notification").path("title").asText()).isEqualTo("新告警：实时");
        assertThat(client.next("counter").path("unread").asInt()).isPositive();

        // 订阅：只收到本组织的任务进度
        s.sendMessage(new TextMessage("{\"type\":\"subscribe\",\"topic\":\"task\",\"id\":\"TSK-W\"}"));
        client.next("subscribed");
        event("task.status-changed", "ORG-B", Map.of("task_id", "TSK-W", "status", "RUNNING", "progress", 10));
        event("task.status-changed", "ORG-A", Map.of("task_id", "TSK-W", "status", "RUNNING", "progress", 50));
        JsonNode progress = client.next("task.progress");
        assertThat(progress.path("progress").asInt()).isEqualTo(50);

        // 续期：同一会话的新令牌可以；其他会话的令牌不行
        s.sendMessage(new TextMessage("{\"type\":\"reauth\",\"token\":\"" + token("A-M1") + "\"}"));
        assertThat(client.next("reauth").path("ok").asBoolean()).isFalse();
        s.sendMessage(new TextMessage("{\"type\":\"reauth\",\"token\":\"" + token("A-ADMIN", Duration.ofHours(3)) + "\"}"));
        assertThat(client.next("reauth").path("ok").asBoolean()).isTrue();

        // 强制下线：立即关闭
        event("iam.session.revoked", "ORG-A", Map.of("session_id", "SES-A-ADMIN", "account_id", "A-ADMIN", "reason", "ADMIN"));
        client.waitClosed();
        assertThat(client.closed.getCode()).isEqualTo(4001);
    }

    @Test
    void webSocketClosesWhenTokenExpiresAndLimitsConnections() throws Exception {
        Client expiring = new Client();
        connect(expiring, token("B-M1", Duration.ofSeconds(1)));
        expiring.waitClosed();
        assertThat(expiring.closed).isNotNull();
        assertThat(expiring.closed.getCode()).isEqualTo(4002);

        List<WebSocketSession> open = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            open.add(connect(new Client(), token("B-M2")));
        }
        Client sixth = new Client();
        connect(sixth, token("B-M2"));
        sixth.waitClosed();
        assertThat(sixth.closed.getCode()).isEqualTo(4003);
        for (WebSocketSession s : open) {
            s.close();
        }

        // 没有令牌不能连接
        assertThatThrownBy(() -> new StandardWebSocketClient().execute(new Client(), new WebSocketHttpHeaders(),
                URI.create("ws://127.0.0.1:" + port + "/ws")).get(10, TimeUnit.SECONDS)).isNotNull();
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
