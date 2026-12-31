package com.basira.iam;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.basira.iam.bootstrap.BootstrapService;
import com.basira.iam.domain.Totp;
import com.basira.sdk.iamclient.IamClient;
import com.basira.sdk.iamclient.IamClientException;
import com.basira.sdk.iamclient.PermissionRegistrar;
import com.basira.sdk.iamclient.RemoteAuthzVersionChecker;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.basira.sdk.security.PermissionDeclaration;
import com.basira.sdk.security.SnapshotPermissionResolver;
import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** 端到端流程：初始化三员 → 登录（TOTP、首次改密）→ 开通组织 → 授权（职责分离）→ 刷新令牌 → 锁定 → 代管访问。 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.springframework.test.context.TestPropertySource(properties = "iam.platform-lockout.per-source=true")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class IamFlowTest {

    static final String DB = TestPostgres.createDatabase("iam");

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> TestPostgres.jdbcUrl(DB));
        r.add("spring.datasource.username", () -> "postgres");
        r.add("spring.datasource.password", () -> "");
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired BootstrapService bootstrap;
    @Autowired com.basira.iam.account.AccountAdminService accountAdmin;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.basira.iam.permission.PermissionRegistry registry;
    @Autowired com.basira.sdk.core.crypto.PasswordHasher hasher;
    @Autowired com.basira.sdk.core.crypto.FieldCipher fieldCipher;
    @org.springframework.boot.test.web.server.LocalServerPort int port;

    Map<String, String> initial;
    final Map<String, byte[]> totpSecrets = new java.util.HashMap<>();
    String sysAdmin;
    String secAdmin;
    String orgId;
    String orgAdmin;
    String member;
    @Autowired
    com.basira.iam.config.SecurityPolicyStore policyStore;
    String memberId;

    @BeforeAll
    void init() {
        var issued = com.basira.iam.config.SystemContext.call(() -> bootstrap.bootstrapByRole("A001", "A002", "A003"));
        initial = new java.util.LinkedHashMap<>();
        issued.forEach(i -> initial.put(i.employeeNo(), i.initialPassword()));
        // 三员初始化按角色分别输出，每个账号的创建都记入审计（评审 Z21）
        assertThat(issued.stream().map(i -> i.role().name()).toList()).containsExactly("SYS_ADMIN", "SEC_ADMIN", "SEC_AUDITOR");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sdk_outbox WHERE topic = 'audit.events' "
                + "AND payload->>'action' = 'iam.platform.bootstrap'", Integer.class)).isEqualTo(3);
    }

    JsonNode call(MockHttpServletRequestBuilder b, String token, Object body) throws Exception {
        return call(b, token, body, null);
    }

    JsonNode call(MockHttpServletRequestBuilder b, String token, Object body, String language) throws Exception {
        if (language != null) {
            b.header("Accept-Language", language);
        }
        b.contentType(MediaType.APPLICATION_JSON).header("Idempotency-Key", UUID.randomUUID().toString());
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        if (body != null) {
            b.content(json.writeValueAsBytes(body));
        }
        var res = mvc.perform(b).andReturn().getResponse();
        JsonNode n = json.readTree(res.getContentAsByteArray());
        ((com.fasterxml.jackson.databind.node.ObjectNode) n).put("http_status", res.getStatus());
        return n;
    }

    /** 完成首次登录（绑定 TOTP 视情况、修改初始密码），返回访问令牌。 */
    String firstLogin(String no, String initialPassword, String newPassword) throws Exception {
        JsonNode r = call(post("/auth/login"), null, Map.of("employee_no", no, "password", initialPassword));
        assertThat(r.get("code").asText()).as(r.toString()).isEqualTo("OK");
        if ("MFA_ENROLL_REQUIRED".equals(r.at("/data/step").asText())) {
            String ticket = r.at("/data/ticket").asText();
            JsonNode e = call(post("/auth/mfa/enroll"), null, Map.of("ticket", ticket));
            byte[] secret = base32(e.at("/data/secret").asText());
            totpSecrets.put(no, secret);
            assertThat(e.at("/data/otpauth_uri").asText()).startsWith("otpauth://totp/Basira:" + no);
            r = call(post("/auth/mfa/enroll/confirm"), null,
                    Map.of("ticket", ticket, "code", Totp.code(secret, Totp.stepOf(Instant.now()))));
            assertThat(r.at("/data/recovery_codes")).hasSize(10);
        }
        assertThat(r.at("/data/step").asText()).isEqualTo("PASSWORD_CHANGE_REQUIRED");
        String ticket = r.at("/data/ticket").asText();
        JsonNode weak = call(post("/auth/password/change-by-ticket"), null, Map.of("ticket", ticket, "new_password", "abc"));
        assertThat(weak.get("code").asText()).isEqualTo("IAM-VALID-0003");
        r = call(post("/auth/password/change-by-ticket"), null,
                Map.of("ticket", ticket, "new_password", newPassword));
        assertThat(r.at("/data/step").asText()).as(r.toString()).isEqualTo("DONE");
        return r.at("/data/tokens/access_token").asText();
    }

    @Test
    @Order(1)
    void platformAdminsLogInWithTotpAndForcedPasswordChange() throws Exception {
        sysAdmin = firstLogin("A001", initial.get("A001"), "Sys-Admin-2026!");
        secAdmin = firstLogin("A002", initial.get("A002"), "Sec-Admin-2026!");
        JsonNode me = call(get("/me"), sysAdmin, null);
        assertThat(me.at("/data/roles/0").asText()).isEqualTo("ROLE-SYS_ADMIN");
        assertThat(me.at("/data/permissions").toString()).contains("iam.org:create").doesNotContain("iam.policy:manage");
        assertThat(me.at("/data/idle_minutes").asInt()).isPositive(); // 前端空闲超时
        assertThat(call(get("/.well-known/jwks.json"), null, null).at("/keys/0/kty").asText()).isEqualTo("RSA");
        // 没有令牌
        assertThat(call(get("/me"), null, null).get("http_status").asInt()).isEqualTo(401);
    }

    @Test
    @Order(2)
    void orgProvisioningAndSeparationOfDuties() throws Exception {
        JsonNode org = call(post("/orgs"), sysAdmin, Map.of("name", "第一分析组"));
        orgId = org.at("/data/id").asText();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM iam_role WHERE org_id = ?", Integer.class, orgId)).isEqualTo(3);
        JsonNode acc = call(post("/accounts"), sysAdmin,
                Map.of("org_id", orgId, "employee_no", "U001", "display_name", "组织管理员"));
        String u001 = acc.at("/data/account_id").asText();
        String u001Pwd = acc.at("/data/initial_password").asText();
        // 工号全平台唯一
        assertThat(call(post("/accounts"), sysAdmin, Map.of("org_id", orgId, "employee_no", "U001", "display_name", "x"))
                .get("code").asText()).isEqualTo("IAM-VALID-0004");
        // 系统管理员不能授予组织管理员（SoD-4）
        assertThat(call(put("/orgs/" + orgId + "/org-admins"), sysAdmin, Map.of("account_ids", new String[] {u001}))
                .get("code").asText()).isEqualTo("IAM-PERM-0001");
        assertThat(call(put("/orgs/" + orgId + "/org-admins"), secAdmin, Map.of("account_ids", new String[] {u001}))
                .get("code").asText()).isEqualTo("OK");

        orgAdmin = firstLogin("U001", u001Pwd, "Org-Admin-2026!");
        JsonNode m = call(post("/org/accounts"), orgAdmin, Map.of("employee_no", "U002", "display_name", "审核员甲"));
        memberId = m.at("/data/account_id").asText();
        String reviewer = orgId + ":REVIEWER";
        assertThat(call(put("/org/accounts/" + memberId + "/roles"), orgAdmin, Map.of("role_ids", new String[] {reviewer}))
                .get("code").asText()).isEqualTo("OK");
        // 管理台列表：角色以 JSON 数组返回
        JsonNode list = call(get("/org/accounts"), orgAdmin, null);
        JsonNode row = null;
        for (JsonNode r : list.get("data")) {
            if (r.get("id").asText().equals(memberId)) {
                row = r;
            }
        }
        assertThat(row).isNotNull();
        assertThat(row.get("roles").isArray()).isTrue();
        assertThat(row.get("roles").get(0).asText()).isEqualTo(reviewer);
        assertThat(call(get("/org/roles"), orgAdmin, null).at("/data").toString()).contains(reviewer);
        // 组织设置：默认不加工作台水印；组织管理员可以开启，/me 返回本组织的设置
        assertThat(call(get("/org/settings"), orgAdmin, null).at("/data/workbench_watermark").asBoolean()).isFalse();
        assertThat(call(get("/me"), orgAdmin, null).at("/data/org_settings/workbench_watermark").asBoolean()).isFalse();
        assertThat(call(put("/org/settings"), orgAdmin, Map.of("workbench_watermark", true)).at("/data/workbench_watermark")
                .asBoolean()).isTrue();
        assertThat(call(get("/me"), orgAdmin, null).at("/data/org_settings/workbench_watermark").asBoolean()).isTrue();
        assertThat(call(put("/org/settings"), orgAdmin, Map.of("workbench_watermark", "yes")).get("code").asText())
                .isEqualTo("SDK-VALID-0001");
        assertThat(call(put("/org/settings"), orgAdmin, Map.of("unknown_key", true)).get("code").asText())
                .isEqualTo("SDK-VALID-0001");
        // 组织管理员不能授予组织管理员角色、不能给自己授权（SoD-3、SoD-5）
        assertThat(call(put("/org/accounts/" + memberId + "/roles"), orgAdmin,
                Map.of("role_ids", new String[] {orgId + ":ORG_ADMIN"})).get("code").asText()).isEqualTo("IAM-PERM-0002");
        assertThat(call(put("/org/accounts/" + u001 + "/roles"), orgAdmin, Map.of("role_ids", new String[] {reviewer}))
                .get("code").asText()).isEqualTo("IAM-PERM-0002");
        // 组织管理员不能管理其他组织的账号
        JsonNode other = call(post("/orgs"), sysAdmin, Map.of("name", "第二分析组"));
        String o2 = call(post("/accounts"), sysAdmin, Map.of("org_id", other.at("/data/id").asText(), "employee_no", "V001",
                "display_name", "x")).at("/data/account_id").asText();
        assertThat(call(put("/org/accounts/" + o2 + "/roles"), orgAdmin, Map.of("role_ids", new String[] {}))
                .get("code").asText()).isEqualTo("IAM-PERM-0005");
        // 平台角色只能授予平台账号；最后一个安全管理员不能被停用
        assertThat(call(put("/accounts/" + memberId + "/platform-roles"), secAdmin, Map.of("role", "SEC_AUDITOR"))
                .get("code").asText()).isEqualTo("IAM-PERM-0002");
        String a002 = jdbc.queryForObject("SELECT id FROM iam_account WHERE employee_no = 'A002'", String.class);
        assertThat(call(post("/accounts/" + a002 + "/disable"), sysAdmin, null).get("code").asText())
                .isEqualTo("IAM-STATE-0003");
        // 敏感操作的审计记录已写入 outbox
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sdk_outbox WHERE topic = 'audit.events' "
                + "AND payload->>'action' = 'iam.org:create' AND payload->>'outcome' = 'SUCCESS'", Integer.class)).isEqualTo(2);
    }

    @Test
    @Order(3)
    void refreshTokenRotationDetectsReuse() throws Exception {
        String pwd = call(post("/org/accounts/" + memberId + "/reset-password"), orgAdmin, null)
                .at("/data/initial_password").asText();
        member = firstLogin("U002", pwd, "Member-Pass-2026!");
        JsonNode login = call(post("/auth/login"), null, Map.of("employee_no", "U002", "password", "Member-Pass-2026!"));
        String r1 = login.at("/data/tokens/refresh_token").asText();
        JsonNode t2 = call(post("/auth/refresh"), null, Map.of("refresh_token", r1));
        String r2 = t2.at("/data/refresh_token").asText();
        assertThat(t2.get("code").asText()).isEqualTo("OK");
        // 旧 refresh token 再次出现：整个会话注销，新的也失效
        assertThat(call(post("/auth/refresh"), null, Map.of("refresh_token", r1)).get("code").asText()).isEqualTo("IAM-AUTH-0015");
        assertThat(call(post("/auth/refresh"), null, Map.of("refresh_token", r2)).get("code").asText()).isEqualTo("IAM-AUTH-0015");
        // 会话注销后访问令牌立即失效
        assertThat(call(get("/me"), t2.at("/data/access_token").asText(), null).get("code").asText()).isEqualTo("IAM-AUTH-0003");
    }

    @Test
    @Order(4)
    void accountLocksAfterRepeatedFailures() throws Exception {
        for (int i = 0; i < 5; i++) {
            assertThat(call(post("/auth/login"), null, Map.of("employee_no", "U002", "password", "wrong")).get("code").asText())
                    .isEqualTo("IAM-AUTH-0010");
        }
        assertThat(call(post("/auth/login"), null, Map.of("employee_no", "U002", "password", "Member-Pass-2026!"))
                .get("code").asText()).isEqualTo("IAM-AUTH-0011");
        assertThat(call(post("/auth/login"), null, Map.of("employee_no", "NOBODY", "password", "x")).get("code").asText())
                .isEqualTo("IAM-AUTH-0010");
    }

    @Test
    @Order(5)
    void delegatedAccessNeedsBothApprovalsAndIsReadOnly() throws Exception {
        JsonNode d = call(post("/delegations"), sysAdmin, Map.of("target_org_id", orgId, "reason", "排查报告导出故障",
                "resources", new String[] {"biz.report"}, "duration_minutes", 30));
        String id = d.at("/data/id").asText();
        assertThat(call(post("/delegations/" + id + "/token"), sysAdmin, null).get("code").asText()).isEqualTo("IAM-STATE-0002");
        // 目标组织不能跳过安全管理员审核
        assertThat(call(post("/delegations/" + id + "/approve"), orgAdmin, Map.of("approve", true)).get("code").asText())
                .isEqualTo("IAM-STATE-0001");
        // 列表按调用人过滤：安全管理员看全部，申请人看自己的，目标组织管理员看进入本组织的
        assertThat(call(get("/delegations"), secAdmin, null).at("/data").toString()).contains(id);
        assertThat(call(get("/delegations"), sysAdmin, null).at("/data/0/target_org_id").asText()).isEqualTo(orgId);
        assertThat(call(get("/delegations"), orgAdmin, null).at("/data/0/id").asText()).isEqualTo(id);
        assertThat(call(get("/delegations"), member, null).get("code").asText()).isEqualTo("IAM-PERM-0001");
        assertThat(call(post("/delegations/" + id + "/review"), secAdmin, Map.of("approve", true)).at("/data/status").asText())
                .isEqualTo("PENDING_ORG");
        assertThat(call(post("/delegations/" + id + "/approve"), orgAdmin, Map.of("approve", true)).at("/data/status").asText())
                .isEqualTo("ACTIVE");
        JsonNode tok = call(post("/delegations/" + id + "/token"), sysAdmin, null);
        String dlg = tok.at("/data/access_token").asText();
        // 代管会话不发 refresh token，会话与 access token 同时到期（2026-12-16 决定）
        assertThat(tok.at("/data/refresh_token").isMissingNode() || tok.at("/data/refresh_token").isNull()).isTrue();
        assertThat(tok.at("/data/session_expires_at").asText()).isEqualTo(tok.at("/data/access_expires_at").asText());
        String dlgHash = jdbc.queryForObject("SELECT refresh_token_hash FROM iam_session WHERE delegation_id = ? ORDER BY created_at DESC LIMIT 1",
                String.class, id);
        assertThat(dlgHash).isNotBlank();
        // 安全管理员查看某账号的会话（强制下线前）
        String sysAdminId = call(get("/me"), sysAdmin, null).at("/data/account_id").asText();
        assertThat(call(get("/sessions?account_id=" + sysAdminId), secAdmin, null).at("/data").toString()).contains(id);
        assertThat(call(get("/sessions?account_id=" + sysAdminId), orgAdmin, null).get("code").asText()).isEqualTo("IAM-PERM-0001");
        JsonNode me = call(get("/me"), dlg, null);
        assertThat(me.at("/data/org_id").asText()).isEqualTo(orgId);
        assertThat(me.at("/data/delegation_grant_id").asText()).isEqualTo(id);
        assertThat(me.at("/data/read_only").asBoolean()).isTrue();
        // 撤销后代管令牌立即失效
        call(post("/delegations/" + id + "/revoke"), orgAdmin, null);
        assertThat(call(get("/me"), dlg, null).get("code").asText()).isEqualTo("IAM-AUTH-0003");
    }

    @Test
    @Order(6)
    void publicCuratorsAreGrantedBySecurityAdminAndMustUseMfa() throws Exception {
        JsonNode acc = call(post("/accounts"), sysAdmin,
                Map.of("org_id", "PUBLIC", "employee_no", "P001", "display_name", "公共数据管理员甲"));
        assertThat(acc.get("code").asText()).as(acc.toString()).isEqualTo("OK");
        String p001 = acc.at("/data/account_id").asText();
        // PUBLIC 组织的账号强制双因素（创建时没有要求也一样）
        assertThat(jdbc.queryForObject("SELECT mfa_required FROM iam_account WHERE id = ?", Boolean.class, p001)).isTrue();

        // PUBLIC 组织不设组织管理员
        assertThat(call(put("/orgs/PUBLIC/org-admins"), secAdmin, Map.of("account_ids", new String[] {p001}))
                .get("code").asText()).isEqualTo("IAM-STATE-0001");
        // 系统管理员不能授予（SoD-4）；业务组织的账号不能成为公共数据管理员（SoD-8）
        assertThat(call(put("/public-curators"), sysAdmin, Map.of("account_ids", new String[] {p001}))
                .get("code").asText()).isEqualTo("IAM-PERM-0001");
        JsonNode wrongOrg = call(put("/public-curators"), secAdmin, Map.of("account_ids", new String[] {memberId}), "en");
        assertThat(wrongOrg.get("code").asText()).isEqualTo("IAM-PERM-0002");
        assertThat(wrongOrg.get("message").asText())
                .isEqualTo("A public data curator must be an account of the public data organization (PUBLIC).");
        assertThat(call(put("/public-curators"), secAdmin, Map.of("account_ids", new String[] {p001}))
                .get("code").asText()).isEqualTo("OK");

        // 其他服务注册的权限点可以预置给公共数据管理员
        com.basira.iam.config.SystemContext.call(() -> registry.register("basira-biz", java.util.List.of(
                new PermissionDeclaration("biz.ontology:manage", "维护本体", "ORG", false, true,
                        java.util.List.of("PUBLIC_CURATOR")))));

        String curator = firstLogin("P001", acc.at("/data/initial_password").asText(), "Curator-Pass-2026!");
        assertThat(totpSecrets).containsKey("P001");
        JsonNode me = call(get("/me"), curator, null);
        assertThat(me.at("/data/org_id").asText()).isEqualTo("PUBLIC");
        assertThat(me.at("/data/roles").toString()).contains("PUBLIC:PUBLIC_CURATOR");
        assertThat(me.at("/data/permissions").toString()).contains("biz.ontology:manage");
        // 公共数据管理员不是组织管理员，不能管理账号
        assertThat(call(post("/org/accounts"), curator, Map.of("employee_no", "P002", "display_name", "x"))
                .get("code").asText()).isEqualTo("IAM-PERM-0001");
    }

    @Test
    @Order(7)
    void errorMessagesFollowAcceptLanguage() throws Exception {
        Map<String, String> wrong = Map.of("employee_no", "NOBODY", "password", "x");
        assertThat(call(post("/auth/login"), null, wrong).get("message").asText()).isEqualTo("工号或密码错误");
        assertThat(call(post("/auth/login"), null, wrong, "en-US,en;q=0.9").get("message").asText())
                .isEqualTo("Incorrect employee ID or password.");
        assertThat(call(post("/auth/login"), null, wrong, "ar").get("message").asText())
                .isEqualTo("الرقم الوظيفي أو كلمة المرور غير صحيحة.");
        // SDK 过滤器产生的错误也按语言返回
        assertThat(call(get("/me"), null, null, "en").get("message").asText())
                .isEqualTo("Your session is no longer valid. Please sign in again.");
        // 多条说明按语言连接
        JsonNode weak = call(post("/auth/password/change"), secAdmin,
                Map.of("old_password", "Sec-Admin-2026!", "new_password", "abc"), "en");
        assertThat(weak.get("code").asText()).as(weak.toString()).isEqualTo("IAM-VALID-0003");
        assertThat(weak.get("message").asText())
                .isEqualTo("Must be at least 10 characters long. Must contain at least 3 of the following: "
                        + "uppercase letters, lowercase letters, digits, symbols.");
    }

    /** 用 SDK 的远程客户端通过真实 HTTP 调用本服务的内部接口：其他服务就是这样拿到授权数据的。 */
    @Test
    @Order(8)
    void otherServicesGetAuthorizationDataOverHttp() throws Exception {
        jdbc.update("INSERT INTO iam_service_client (id, secret_hash, permissions, status) VALUES (?, ?, ?::text[], 'ACTIVE')",
                "basira-biz", hasher.hash("biz-secret"), "{data.public:write}");
        var client = new IamClient(java.net.URI.create("http://127.0.0.1:" + port), java.time.Duration.ofSeconds(5));
        var clock = java.time.Clock.systemUTC();

        // 错误的密钥换不到令牌
        assertThatThrownBy(() -> client.fetchServiceToken("basira-biz", "wrong"))
                .isInstanceOfSatisfying(IamClientException.class, e -> assertThat(e.code()).isEqualTo("IAM-AUTH-0016"));
        ServiceTokenProvider tokens = ServiceTokenProvider.of(client, "basira-biz", "biz-secret", clock);

        // 注册权限点：只发送本服务前缀的权限点，预置给 REVIEWER 后已开通组织的审核员角色立即获得
        var registrar = new PermissionRegistrar(client, tokens, "basira-biz", java.util.List.of(
                new PermissionDeclaration("biz.report:submit", "提交报告", "ORG", true, false,
                        java.util.List.of("REVIEWER", "MEMBER"))), () -> { });
        long version = registrar.registerOnce();
        assertThat(jdbc.queryForObject("SELECT service FROM iam_permission WHERE code = 'biz.report:submit'", String.class))
                .isEqualTo("basira-biz");

        var resolver = new SnapshotPermissionResolver(since -> tokens.call(t -> client.permissionSnapshot(since, t)));
        resolver.refresh();
        assertThat(resolver.version()).isEqualTo(version);
        assertThat(resolver.permissionsOf(java.util.List.of(orgId + ":REVIEWER"))).contains("biz.report:submit");
        assertThat(resolver.permissionsOf(java.util.List.of("ROLE-SYS_ADMIN"))).contains("iam.org:create")
                .doesNotContain("biz.report:submit");
        com.basira.sdk.security.PermissionSnapshot latest = tokens.call(t -> client.permissionSnapshot(version, t));
        assertThat(latest).isNull();

        // 授权版本：角色变化后版本增加，停用的账号返回 -1
        var checker = new RemoteAuthzVersionChecker(client, tokens, clock, java.time.Duration.ofSeconds(60),
                java.time.Duration.ofMinutes(5));
        int before = checker.currentVersion(memberId);
        assertThat(before).isPositive();
        call(put("/org/accounts/" + memberId + "/roles"), orgAdmin, Map.of("role_ids", new String[] {orgId + ":MEMBER"}));
        checker.evict(memberId);
        assertThat(checker.currentVersion(memberId)).isGreaterThan(before);
        call(post("/org/accounts/" + memberId + "/disable"), orgAdmin, null);
        checker.evict(memberId);
        assertThat(checker.currentVersion(memberId)).isEqualTo(-1);
        assertThat(checker.currentVersion("ACC-NOBODY")).isEqualTo(-1);

        // 收件人解析：按组织和角色、按 ID（停用的账号不返回）
        String svc = tokens.get();
        assertThat(client.accounts(orgId, "ORG_ADMIN", svc)).extracting(IamClient.AccountInfo::orgId).containsOnly(orgId);
        assertThat(client.accounts(orgId, "ORG_ADMIN", svc)).isNotEmpty();
        assertThat(client.accountsByIds(java.util.List.of(memberId, "ACC-NOBODY"), svc)).isEmpty(); // 已停用
        var admins = client.accounts("PLATFORM", "SYS_ADMIN", svc);
        assertThat(admins).singleElement().satisfies(a -> {
            assertThat(a.employeeNo()).isEqualTo("A001");
            assertThat(a.displayName()).isNotBlank();
        });
        assertThat(client.accountsByIds(java.util.List.of(admins.get(0).id()), svc)).hasSize(1);
        assertThat(client.orgs(svc)).extracting(IamClient.OrgInfo::id).contains(orgId, "PUBLIC").doesNotContain("PLATFORM");

        // 审批流程校验用（评审 Z28）：角色的状态、权限点、持有人数；不存在的编码不返回；没有组织时查角色模板
        var roles = client.roles(orgId, java.util.List.of("ORG_ADMIN", "REVIEWER", "NO_SUCH_ROLE"), svc);
        assertThat(roles).extracting(IamClient.RoleInfo::code).containsExactly("ORG_ADMIN", "REVIEWER");
        assertThat(roles.get(0).holders()).isPositive();
        assertThat(roles.get(1).permissions()).contains("biz.report:submit");
        assertThat(roles.get(1).status()).isEqualTo("ACTIVE");
        var tpl = client.roles(null, java.util.List.of("REVIEWER"), svc);
        assertThat(tpl).singleElement().satisfies(r -> {
            assertThat(r.permissions()).contains("biz.report:submit");
            assertThat(r.holders()).isNull();
        });
        // 按权限点过滤：组织管理员没有 biz.report:submit
        assertThat(client.accounts(orgId, "ORG_ADMIN", java.util.List.of("biz.report:submit"), svc)).isEmpty();
        assertThat(client.accounts(orgId, "ORG_ADMIN", java.util.List.of(), svc)).isNotEmpty();

        // 内部接口不接受用户令牌
        assertThatThrownBy(() -> client.authz(memberId, orgAdmin))
                .isInstanceOfSatisfying(IamClientException.class, e -> assertThat(e.httpStatus()).isEqualTo(403));
    }

    /** 角色模板（安全管理员）、组织自定义角色（组织管理员）。 */
    @Test
    @Order(9)
    void roleTemplatesAndCustomRoles() throws Exception {
        java.util.function.Supplier<Long> register = () -> com.basira.iam.config.SystemContext.call(() -> registry.register("basira-biz", java.util.List.of(
                new PermissionDeclaration("biz.report:submit", "提交报告", "ORG", true, false, java.util.List.of("REVIEWER", "MEMBER")),
                new PermissionDeclaration("biz.workbench:read", "使用工作台", "ORG", true, false, java.util.List.of("REVIEWER", "MEMBER")),
                new PermissionDeclaration("biz.report:export", "导出报告文件", "ORG", true, true, java.util.List.of()))));
        register.get();
        String reviewer = orgId + ":REVIEWER";
        java.util.function.Function<String, java.util.Set<String>> perms = role ->
                registry.snapshotSince(0).rolePermissions().getOrDefault(role, java.util.Set.of());
        assertThat(perms.apply(reviewer)).contains("biz.workbench:read").doesNotContain("biz.report:export");

        // 权限点目录、模板只有安全管理员能看
        assertThat(call(get("/permissions"), secAdmin, null).at("/data").toString()).contains("biz.report:export");
        assertThat(call(get("/permissions"), sysAdmin, null).get("code").asText()).isEqualTo("IAM-PERM-0001");
        assertThat(call(get("/role-templates"), orgAdmin, null).get("code").asText()).isEqualTo("IAM-PERM-0001");
        JsonNode tpl = null;
        for (JsonNode t : call(get("/role-templates"), secAdmin, null).get("data")) {
            if (t.get("code").asText().equals("REVIEWER")) {
                tpl = t;
            }
        }
        assertThat(tpl).isNotNull();
        String tplId = tpl.get("id").asText();
        int v = tpl.get("version").asInt();
        java.util.List<String> wanted = new java.util.ArrayList<>();
        tpl.get("permissions").forEach(p -> wanted.add(p.asText()));
        wanted.remove("biz.workbench:read");
        wanted.add("biz.report:export");

        // 版本不对、放入平台权限点或组织管理类权限点都被拒绝
        assertThat(call(put("/role-templates/" + tplId), secAdmin, Map.of("expected_version", v + 5, "permissions", wanted))
                .get("code").asText()).isEqualTo("SDK-CONFLICT-0001");
        assertThat(call(put("/role-templates/" + tplId), secAdmin, Map.of("expected_version", v,
                "permissions", java.util.List.of("iam.org:create"))).get("code").asText()).isEqualTo("IAM-VALID-0007");
        assertThat(call(put("/role-templates/" + tplId), secAdmin, Map.of("expected_version", v,
                "permissions", java.util.List.of("iam.org-account:create"))).get("code").asText()).isEqualTo("IAM-VALID-0007");
        assertThat(call(put("/role-templates/" + tplId), secAdmin, Map.of("expected_version", v,
                "permissions", java.util.List.of("no.such:permission"))).get("code").asText()).isEqualTo("IAM-VALID-0007");

        // 修改模板：同步到各组织的预置审核员角色
        long before = registry.currentVersion();
        JsonNode upd = call(put("/role-templates/" + tplId), secAdmin, Map.of("expected_version", v, "permissions", wanted));
        assertThat(upd.get("code").asText()).as(upd.toString()).isEqualTo("OK");
        assertThat(upd.at("/data/version").asInt()).isEqualTo(v + 1);
        assertThat(upd.at("/data/removed").toString()).contains("biz.workbench:read");
        assertThat(upd.at("/data/roles_synced").asInt()).isGreaterThanOrEqualTo(2);   // 前面的测试开通了两个组织
        assertThat(registry.currentVersion()).isGreaterThan(before);
        assertThat(perms.apply(reviewer)).contains("biz.report:export").doesNotContain("biz.workbench:read");
        assertThat(perms.apply(orgId + ":MEMBER")).contains("biz.workbench:read");   // 其他模板不变

        // 服务重新注册（重启）不会把安全管理员去掉的预置权限补回
        register.get();
        assertThat(perms.apply(reviewer)).doesNotContain("biz.workbench:read");
        assertThat(call(get("/role-templates/" + tplId), secAdmin, null).at("/data/excluded").toString()).contains("biz.workbench:read");

        // 自定义角色：只能从对组织开放的权限点中选（SoD-6）
        String grantable = call(get("/org/permissions"), orgAdmin, null).at("/data").toString();
        assertThat(grantable).contains("biz.report:export").doesNotContain("iam.org-account:create").doesNotContain("iam.org:create");
        assertThat(call(get("/org/permissions"), sysAdmin, null).get("code").asText()).isEqualTo("IAM-PERM-0001");
        assertThat(call(post("/org/roles"), orgAdmin, Map.of("code", "BAD", "name", "x",
                "permissions", java.util.List.of("iam.org-account:create"))).get("code").asText()).isEqualTo("IAM-VALID-0007");
        assertThat(call(post("/org/roles"), orgAdmin, Map.of("code", "REVIEWER", "name", "x",
                "permissions", java.util.List.of())).get("code").asText()).isEqualTo("IAM-VALID-0008");
        assertThat(call(post("/org/roles"), orgAdmin, Map.of("code", "bad-code", "name", "x",
                "permissions", java.util.List.of())).get("code").asText()).isEqualTo("IAM-VALID-0006");
        assertThat(call(post("/org/roles"), sysAdmin, Map.of("code", "EXPORTER", "name", "x",
                "permissions", java.util.List.of())).get("code").asText()).isEqualTo("IAM-PERM-0001");
        JsonNode created = call(post("/org/roles"), orgAdmin, Map.of("code", "EXPORTER", "name", "报告导出员",
                "permissions", java.util.List.of("biz.report:export", "biz.workbench:read")));
        assertThat(created.get("code").asText()).as(created.toString()).isEqualTo("OK");
        String exporter = created.at("/data/id").asText();
        assertThat(exporter).isEqualTo(orgId + ":EXPORTER");
        assertThat(created.at("/data/kind").asText()).isEqualTo("CUSTOM");
        assertThat(call(post("/org/roles"), orgAdmin, Map.of("code", "EXPORTER", "name", "y",
                "permissions", java.util.List.of())).get("code").asText()).isEqualTo("IAM-VALID-0008");
        assertThat(perms.apply(exporter)).containsExactlyInAnyOrder("biz.report:export", "biz.workbench:read");

        // 授予成员；列表中带权限点和持有人数
        assertThat(call(put("/org/accounts/" + memberId + "/roles"), orgAdmin,
                Map.of("role_ids", new String[] {reviewer, exporter})).get("code").asText()).isEqualTo("OK");
        JsonNode one = call(get("/org/roles/" + exporter), orgAdmin, null);
        assertThat(one.at("/data/holders").asInt()).isEqualTo(1);
        assertThat(call(get("/org/roles"), orgAdmin, null).at("/data").toString()).contains("\"permissions\"").contains(exporter);

        // 组织管理员不能改预置角色，也不能改其他组织的角色
        assertThat(call(put("/org/roles/" + reviewer), orgAdmin, Map.of("expected_version", 1, "name", "x"))
                .get("code").asText()).isEqualTo("IAM-VALID-0006");
        String otherOrg = jdbc.queryForObject("SELECT id FROM iam_org WHERE name = '第二分析组'", String.class);
        assertThat(call(put("/org/roles/" + otherOrg + ":MEMBER"), orgAdmin, Map.of("expected_version", 1, "name", "x"))
                .get("code").asText()).isEqualTo("IAM-VALID-0006");

        // 修改权限、停用：停用后持有人失去这些权限，也不能再授予
        int rv = one.at("/data/version").asInt();
        JsonNode changed = call(put("/org/roles/" + exporter), orgAdmin, Map.of("expected_version", rv,
                "permissions", java.util.List.of("biz.report:export")));
        assertThat(changed.at("/data/permissions").toString()).isEqualTo("[\"biz.report:export\"]");
        assertThat(call(put("/org/roles/" + exporter), orgAdmin, Map.of("expected_version", rv,
                "status", "DISABLED")).get("code").asText()).isEqualTo("SDK-CONFLICT-0001");
        assertThat(call(put("/org/roles/" + exporter), orgAdmin, Map.of("expected_version", rv + 1,
                "status", "DISABLED")).at("/data/status").asText()).isEqualTo("DISABLED");
        assertThat(registry.snapshotSince(0).rolePermissions()).doesNotContainKey(exporter);
        assertThat(call(put("/org/accounts/" + memberId + "/roles"), orgAdmin,
                Map.of("role_ids", new String[] {exporter})).get("code").asText()).isEqualTo("IAM-VALID-0006");

        // 安全管理员再把权限点加回模板：撤销排除记录；自定义角色不受模板影响
        JsonNode back = call(get("/role-templates/" + tplId), secAdmin, null).get("data");
        java.util.List<String> again = new java.util.ArrayList<>();
        back.get("permissions").forEach(p -> again.add(p.asText()));
        again.add("biz.workbench:read");
        JsonNode restored = call(put("/role-templates/" + tplId), secAdmin, Map.of("expected_version", back.get("version").asInt(),
                "name", "审核员", "permissions", again));
        assertThat(restored.at("/data/excluded").toString()).doesNotContain("biz.workbench:read");
        assertThat(perms.apply(reviewer)).contains("biz.workbench:read", "biz.report:export");
        assertThat(jdbc.queryForObject("SELECT status FROM iam_role WHERE id = ?", String.class, exporter)).isEqualTo("DISABLED");

        // 审计
        for (String action : java.util.List.of("iam.role-template:update", "iam.org-role:create", "iam.org-role:update")) {
            assertThat(jdbc.queryForObject("SELECT count(*) FROM sdk_outbox WHERE topic = 'audit.events' AND payload->>'action' = ? "
                    + "AND payload->>'outcome' = 'SUCCESS'", Integer.class, action)).as(action).isGreaterThan(0);
        }
    }

    /** 安全策略（安全管理员）：整体替换、范围校验、版本检查，修改立即生效。 */
    @Test
    @Order(10)
    void securityPolicies() throws Exception {
        assertThat(call(get("/security-policies"), sysAdmin, null).get("code").asText()).isEqualTo("IAM-PERM-0001");
        JsonNode list = call(get("/security-policies"), secAdmin, null).get("data");
        assertThat(list.toString()).contains("\"password\"", "\"lockout\"", "\"session\"", "\"limits\"");
        JsonNode lockout = call(get("/security-policies/lockout"), secAdmin, null).get("data");
        int v = lockout.get("version").asInt();

        java.util.function.Function<Map<String, Object>, String> put = body -> {
            try {
                return call(put("/security-policies/lockout"), secAdmin, body).get("code").asText();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        };
        assertThat(put.apply(Map.of("expected_version", v + 1, "value", Map.of("max_failures", 6, "lock_minutes", 20))))
                .isEqualTo("SDK-CONFLICT-0001");
        assertThat(put.apply(Map.of("expected_version", v, "value", Map.of("max_failures", 100, "lock_minutes", 20))))
                .isEqualTo("SDK-VALID-0001");
        assertThat(put.apply(Map.of("expected_version", v, "value", Map.of("max_failures", 6))))
                .isEqualTo("SDK-VALID-0001");
        assertThat(put.apply(Map.of("expected_version", v, "value", Map.of("max_failures", 6, "lock_minutes", 20, "x", 1))))
                .isEqualTo("SDK-VALID-0001");
        assertThat(call(put("/security-policies/session"), secAdmin, Map.of("expected_version", 1, "value",
                Map.of("idle_minutes", 120, "absolute_hours", 1, "admin_max_sessions", 1, "user_max_sessions", 3)))
                .get("code").asText()).isEqualTo("SDK-VALID-0001");
        assertThat(call(put("/security-policies/nope"), secAdmin, Map.of("expected_version", 1, "value", Map.of()))
                .get("code").asText()).isEqualTo("SDK-NOTFOUND-0001");

        JsonNode ok = call(put("/security-policies/lockout"), secAdmin,
                Map.of("expected_version", v, "value", Map.of("max_failures", 6, "lock_minutes", 20)));
        assertThat(ok.get("code").asText()).as(ok.toString()).isEqualTo("OK");
        assertThat(ok.at("/data/version").asInt()).isEqualTo(v + 1);
        assertThat(policyStore.lockout().maxFailures()).isEqualTo(6);
        assertThat(policyStore.lockout().lockDuration()).isEqualTo(java.time.Duration.ofMinutes(20));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sdk_outbox WHERE topic = 'audit.events' AND payload->>'action' = "
                + "'iam.policy:manage' AND payload->>'outcome' = 'SUCCESS'", Integer.class)).isEqualTo(1);
        // 恢复默认值
        call(put("/security-policies/lockout"), secAdmin, Map.of("expected_version", v + 1, "value", Map.of("max_failures", 5, "lock_minutes", 15)));
        assertThat(policyStore.lockout().maxFailures()).isEqualTo(5);
    }

    /** 本人双因素、联系方式（加密存储、列表打码）、服务凭据管理、吊销全部会话、组织归档、字段密钥重新加密。 */
    @Test
    @Order(11)
    void selfServiceAndOperations() throws Exception {
        // --- 联系方式：创建时写入，库中为密文，列表打码，明文查看记审计 ---
        JsonNode acc = call(post("/org/accounts"), orgAdmin, Map.of("employee_no", "U010", "display_name", "联系人",
                "phone", "138-0013-8000", "email", "Analyst@Example.CN"));
        String u010 = acc.at("/data/account_id").asText();
        byte[] enc = jdbc.queryForObject("SELECT phone_enc FROM iam_account WHERE id = ?", byte[].class, u010);
        assertThat(new String(enc, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("13800138000");
        String listed = call(get("/org/accounts"), orgAdmin, null).toString();
        assertThat(listed).contains("138****8000", "a***@example.cn").doesNotContain("13800138000");
        assertThat(call(get("/org/accounts/" + u010 + "/contact"), orgAdmin, null).at("/data/phone").asText())
                .isEqualTo("13800138000");
        assertThat(call(put("/org/accounts/" + u010 + "/contact"), orgAdmin, Map.of("phone", "12ab")).get("code").asText())
                .isEqualTo("SDK-VALID-0001");
        assertThat(call(get("/accounts?org_id=" + orgId), sysAdmin, null).toString()).contains("138****8000");
        String u010Pwd = call(post("/org/accounts/" + u010 + "/reset-password"), orgAdmin, null)
                .at("/data/initial_password").asText();
        assertThat(call(put("/org/accounts/" + u010 + "/roles"), orgAdmin, Map.of("role_ids", new String[] {orgId + ":MEMBER"}))
                .get("code").asText()).isEqualTo("OK");
        String u010Token = firstLogin("U010", u010Pwd, "Contact-Pass-2026!");

        // --- 同事选择器：只列本组织在用账号（不含自己、被锁定的 U002、其他组织、联系方式），可按姓名/工号和角色过滤 ---
        JsonNode mates = call(get("/me/colleagues"), u010Token, null);
        assertThat(mates.get("code").asText()).as(mates.toString()).isEqualTo("OK");
        assertThat(mates.at("/data").toString()).contains("U001").doesNotContain("U010", "U002", "V001", "phone", "138");
        assertThat(call(get("/me/colleagues").param("q", "组织"), u010Token, null).at("/data/0/employee_no")
                .asText()).isEqualTo("U001");
        JsonNode admins = call(get("/me/colleagues?role=ORG_ADMIN"), u010Token, null).get("data");
        assertThat(admins).hasSize(1);
        assertThat(admins.get(0).get("employee_no").asText()).isEqualTo("U001");
        assertThat(call(get("/me/colleagues?role=NO_SUCH_ROLE"), u010Token, null).get("data")).isEmpty();
        assertThat(call(get("/me/colleagues"), orgAdmin, null).get("http_status").asInt()).isEqualTo(403);
        assertThat(call(get("/me/share-orgs"), u010Token, null).get("http_status").asInt()).isEqualTo(403);
        assertThat(call(put("/me/contact"), u010Token, Map.of("phone", "+97150123456", "email", "")).at("/data/phone")
                .asText()).isEqualTo("+97150123456");
        assertThat(call(get("/me/contact"), u010Token, null).at("/data/email").isNull()).isTrue();

        // --- 本人绑定、改绑、重新生成恢复码、解绑双因素 ---
        assertThat(call(get("/me/mfa"), u010Token, null).at("/data/bound").asBoolean()).isFalse();
        assertThat(call(post("/me/mfa"), u010Token, Map.of("password", "wrong")).get("code").asText())
                .isEqualTo("IAM-VALID-0009");
        JsonNode begin = call(post("/me/mfa"), u010Token, Map.of("password", "Contact-Pass-2026!"));
        byte[] secret = base32(begin.at("/data/secret").asText());
        assertThat(call(post("/me/mfa/confirm"), u010Token, Map.of("code", "000000")).get("code").asText())
                .isEqualTo("IAM-VALID-0009");
        JsonNode bound = call(post("/me/mfa/confirm"), u010Token,
                Map.of("code", Totp.code(secret, Totp.stepOf(Instant.now()))));
        assertThat(bound.at("/data/recovery_codes")).hasSize(10);
        JsonNode st = call(get("/me/mfa"), u010Token, null).get("data");
        assertThat(st.get("bound").asBoolean()).isTrue();
        assertThat(st.get("recovery_codes_left").asInt()).isEqualTo(10);
        // 已绑定：再次操作要动态口令或恢复码
        assertThat(call(post("/me/mfa/recovery-codes"), u010Token, Map.of("password", "Contact-Pass-2026!"))
                .get("code").asText()).isEqualTo("IAM-VALID-0009");
        String recovery = bound.at("/data/recovery_codes/0").asText();
        JsonNode regen = call(post("/me/mfa/recovery-codes"), u010Token,
                Map.of("password", "Contact-Pass-2026!", "code", recovery));
        assertThat(regen.at("/data/recovery_codes")).hasSize(10);
        assertThat(call(delete("/me/mfa"), u010Token, Map.of("password", "Contact-Pass-2026!",
                "code", regen.at("/data/recovery_codes/0").asText())).get("code").asText()).isEqualTo("OK");
        assertThat(call(get("/me/mfa"), u010Token, null).at("/data/bound").asBoolean()).isFalse();
        // 平台账号必须使用双因素，不能解绑
        assertThat(call(delete("/me/mfa"), sysAdmin, Map.of("password", "Sys-Admin-2026!", "code", "x")).get("code")
                .asText()).isEqualTo("IAM-STATE-0001");

        // --- 服务凭据：系统管理员创建、轮换，安全管理员授权 ---
        assertThat(call(post("/service-clients"), secAdmin, Map.of("id", "basira-test")).get("code").asText())
                .isEqualTo("IAM-PERM-0001");
        JsonNode created = call(post("/service-clients"), sysAdmin, Map.of("id", "basira-test", "description", "测试"));
        String s1 = created.at("/data/client_secret").asText();
        assertThat(s1).hasSizeGreaterThan(30);
        assertThat(call(post("/service-clients"), sysAdmin, Map.of("id", "basira-test")).get("code").asText())
                .isEqualTo("IAM-VALID-0010");
        assertThat(call(post("/service-clients"), sysAdmin, Map.of("id", "Bad Id")).get("code").asText())
                .isEqualTo("SDK-VALID-0001");
        assertThat(call(get("/service-clients"), secAdmin, null).toString()).contains("basira-test")
                .doesNotContain("secret_hash");
        int v = call(get("/service-clients/basira-test"), secAdmin, null).at("/data/version").asInt();
        assertThat(call(put("/service-clients/basira-test/permissions"), sysAdmin,
                Map.of("expected_version", v, "permissions", java.util.List.of("iam.org:read"))).get("code").asText())
                .isEqualTo("IAM-PERM-0001");
        assertThat(call(put("/service-clients/basira-test/permissions"), secAdmin,
                Map.of("expected_version", v, "permissions", java.util.List.of("no.such:perm"))).get("code").asText())
                .isEqualTo("IAM-VALID-0007");
        JsonNode granted = call(put("/service-clients/basira-test/permissions"), secAdmin,
                Map.of("expected_version", v, "permissions", java.util.List.of("iam.org:read")));
        assertThat(granted.at("/data/permissions/0").asText()).isEqualTo("iam.org:read");
        var client = new IamClient(java.net.URI.create("http://127.0.0.1:" + port), java.time.Duration.ofSeconds(5));
        assertThat(client.fetchServiceToken("basira-test", s1).token()).isNotBlank();
        // 轮换：宽限期内旧密钥仍可用；宽限期为 0 时立即失效
        String s2 = call(post("/service-clients/basira-test/rotate-secret"), sysAdmin, Map.of("grace_hours", 24))
                .at("/data/client_secret").asText();
        assertThat(client.fetchServiceToken("basira-test", s1).token()).isNotBlank();
        assertThat(client.fetchServiceToken("basira-test", s2).token()).isNotBlank();
        String s3 = call(post("/service-clients/basira-test/rotate-secret"), sysAdmin, Map.of("grace_hours", 0))
                .at("/data/client_secret").asText();
        assertThatThrownBy(() -> client.fetchServiceToken("basira-test", s2)).isInstanceOf(IamClientException.class);
        assertThat(client.fetchServiceToken("basira-test", s3).token()).isNotBlank();
        assertThat(call(post("/service-clients/basira-test/disable"), sysAdmin, null).at("/data/status").asText())
                .isEqualTo("DISABLED");
        assertThatThrownBy(() -> client.fetchServiceToken("basira-test", s3)).isInstanceOf(IamClientException.class);

        // --- 吊销全部会话：操作人自己的会话保留 ---
        assertThat(call(post("/sessions/revoke-all"), secAdmin, Map.of()).get("code").asText()).isEqualTo("SDK-VALID-0001");
        assertThat(call(post("/sessions/revoke-all"), sysAdmin, Map.of("reason", "x")).get("code").asText())
                .isEqualTo("IAM-PERM-0001");
        JsonNode revoked = call(post("/sessions/revoke-all"), secAdmin, Map.of("reason", "Redis 数据丢失", "org_id", orgId));
        assertThat(revoked.at("/data/revoked").asInt()).isPositive();
        assertThat(call(get("/me"), u010Token, null).get("code").asText()).isEqualTo("IAM-AUTH-0003");
        assertThat(call(get("/me"), secAdmin, null).get("code").asText()).isEqualTo("OK");
        assertThat(call(get("/me"), sysAdmin, null).get("code").asText()).isEqualTo("OK"); // 只吊销了该组织

        // --- 组织归档：先停用；停用后不能登录；归档不可逆 ---
        assertThat(call(post("/orgs/" + orgId + "/archive"), sysAdmin, null).get("code").asText()).isEqualTo("IAM-STATE-0001");
        assertThat(call(post("/orgs/" + orgId + "/disable"), sysAdmin, null).get("code").asText()).isEqualTo("OK");
        assertThat(call(post("/auth/login"), null, Map.of("employee_no", "U010", "password", "Contact-Pass-2026!"))
                .get("code").asText()).isEqualTo("IAM-AUTH-0012");
        JsonNode archived = call(post("/orgs/" + orgId + "/archive"), sysAdmin, null);
        assertThat(archived.at("/data/status").asText()).isEqualTo("ARCHIVED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sdk_outbox WHERE topic = 'iam.events' "
                + "AND payload::text LIKE '%iam.org.archived%'", Integer.class)).isPositive();

        // --- 字段密钥轮换：用旧密钥（编号 9）加密的值被后台任务重新加密 ---
        byte[] oldKey = new byte[32];
        java.util.Arrays.fill(oldKey, (byte) 7);
        var legacy = new com.basira.sdk.core.crypto.AesGcmFieldCipher(Map.of(9, oldKey), 9);
        jdbc.update("UPDATE iam_account SET email_enc = ? WHERE id = ?",
                legacy.encrypt("old@example.cn".getBytes(java.nio.charset.StandardCharsets.UTF_8)), u010);
        // 相当于配置了“当前密钥 + 旧密钥 9”的加密器
        var mixed = new com.basira.sdk.core.crypto.FieldCipher() {
            public byte[] encrypt(byte[] p) {
                return fieldCipher.encrypt(p);
            }

            public byte[] decrypt(byte[] c) {
                return (c[0] & 0xFF) == 9 ? legacy.decrypt(c) : fieldCipher.decrypt(c);
            }

            public boolean isCurrent(byte[] c) {
                return fieldCipher.isCurrent(c);
            }

            public int currentKeyId() {
                return fieldCipher.currentKeyId();
            }
        };
        var rotation = new com.basira.iam.config.FieldKeyRotation(jdbc, mixed);
        assertThat(rotation.runOnce()).isEqualTo(1);
        assertThat(rotation.runOnce()).isZero();
        assertThat(call(get("/accounts/" + u010 + "/contact"), sysAdmin, null).at("/data/email").asText())
                .isEqualTo("old@example.cn");
    }

    /** 评审 6.0 第 1、2、9 项：停用账号不复活；安全管理员只能重置管理员；双因素不能靠重输口令暴力猜测。 */
    @Test
    @Order(20)
    void disabledAccountsStayDisabledAndAdminResetIsScoped() throws Exception {
        String org = call(post("/orgs"), sysAdmin, Map.of("name", "评审回归组")).at("/data/id").asText();
        JsonNode m = call(post("/accounts"), sysAdmin, Map.of("org_id", org, "employee_no", "R001", "display_name", "成员"));
        String r001 = m.at("/data/account_id").asText();
        firstLogin("R001", m.at("/data/initial_password").asText(), "Review-Member-2026!");
        JsonNode adm = call(post("/accounts"), sysAdmin, Map.of("org_id", org, "employee_no", "R002", "display_name", "管理员"));
        String r002 = adm.at("/data/account_id").asText();
        assertThat(call(put("/orgs/" + org + "/org-admins"), secAdmin, Map.of("account_ids", new String[] {r002}))
                .get("code").asText()).isEqualTo("OK");
        // 授予组织管理员时强制双因素
        assertThat(jdbc.queryForObject("SELECT mfa_required FROM iam_account WHERE id = ?", Boolean.class, r002)).isTrue();

        // 安全管理员不能重置普通成员；重置组织管理员须写原因、须第二人确认（评审 Z05）
        assertThat(call(post("/accounts/" + r001 + "/reset-mfa").header("X-Operation-Reason", "x"), secAdmin, null)
                .get("code").asText()).isEqualTo("IAM-PERM-0002");
        assertThat(call(post("/accounts/" + r002 + "/reset-mfa"), secAdmin, null).get("code").asText())
                .isEqualTo("SDK-VALID-0001");
        JsonNode req = call(post("/accounts/" + r002 + "/reset-mfa").header("X-Operation-Reason", "%E4%B8%A2%E5%A4%B1%E6%89%8B%E6%9C%BA"),
                secAdmin, null);
        assertThat(req.at("/data/status").asText()).as(req.toString()).isEqualTo("PENDING");
        assertThat(req.at("/data/reason").asText()).isEqualTo("丢失手机");
        String rid = req.at("/data/id").asText();
        // 同一账号不能同时有两个申请
        assertThat(call(post("/accounts/" + r002 + "/reset-mfa").header("X-Operation-Reason", "again"), secAdmin, null)
                .get("code").asText()).isEqualTo("IAM-STATE-0001");
        // 未确认不能执行；申请人自己不能确认（也没有确认权限）
        assertThat(call(post("/accounts/credential-resets/" + rid + "/execute"), secAdmin, null).get("code").asText())
                .isEqualTo("IAM-STATE-0001");
        assertThat(call(post("/accounts/credential-resets/" + rid + "/decide"), secAdmin, Map.of("approve", true))
                .get("code").asText()).isNotEqualTo("OK");
        // 系统管理员确认；系统管理员不能代为执行
        assertThat(call(post("/accounts/credential-resets/" + rid + "/decide"), sysAdmin, Map.of("approve", true))
                .at("/data/status").asText()).isEqualTo("APPROVED");
        assertThat(call(post("/accounts/credential-resets/" + rid + "/execute"), sysAdmin, null).get("code").asText())
                .isNotEqualTo("OK");
        assertThat(call(post("/accounts/credential-resets/" + rid + "/execute"), secAdmin, null).at("/data/initial_password")
                .asText()).isNotBlank();
        assertThat(call(post("/accounts/credential-resets/" + rid + "/execute"), secAdmin, null).get("code").asText())
                .isEqualTo("IAM-STATE-0001");
        assertThat(call(get("/accounts/credential-resets"), sysAdmin, null).at("/data/0/status").asText()).isEqualTo("DONE");
        // 通知本人：事件写到被重置人所在组织
        assertThat(jdbc.queryForObject("SELECT count(*) FROM sdk_outbox WHERE topic = 'iam.events' "
                + "AND payload->>'type' = 'iam.account.mfa-reset' AND payload->'data'->>'account_id' = ? "
                + "AND payload->'data'->>'org_id' = ?", Integer.class, r002, org)).isEqualTo(1);

        // 停用后连续输错：状态保持停用，锁定到期后用正确密码也不能登录
        assertThat(call(post("/accounts/" + r001 + "/disable"), sysAdmin, null).get("code").asText()).isEqualTo("OK");
        for (int i = 0; i < 5; i++) {
            call(post("/auth/login"), null, Map.of("employee_no", "R001", "password", "wrong"));
        }
        assertThat(jdbc.queryForObject("SELECT status FROM iam_account WHERE id = ?", String.class, r001)).isEqualTo("DISABLED");
        // 锁定期间仍限速
        assertThat(call(post("/auth/login"), null, Map.of("employee_no", "R001", "password", "Review-Member-2026!"))
                .get("code").asText()).isEqualTo("IAM-AUTH-0011");
        jdbc.update("UPDATE iam_account SET locked_until = now() - interval '1 minute' WHERE id = ?", r001);
        assertThat(call(post("/auth/login"), null, Map.of("employee_no", "R001", "password", "Review-Member-2026!"))
                .get("code").asText()).isEqualTo("IAM-AUTH-0012");
        assertThat(jdbc.queryForObject("SELECT status FROM iam_account WHERE id = ?", String.class, r001)).isEqualTo("DISABLED");
        // 解锁、重置都不能让停用的账号复活
        call(post("/accounts/" + r001 + "/unlock"), secAdmin, null);
        call(post("/accounts/" + r001 + "/unlock"), sysAdmin, null);
        assertThat(jdbc.queryForObject("SELECT status FROM iam_account WHERE id = ?", String.class, r001)).isEqualTo("DISABLED");

        // 双因素：口令正确不清零失败次数，交替输入后照样锁定
        JsonNode p = call(post("/accounts"), sysAdmin, Map.of("org_id", "PUBLIC", "employee_no", "P099", "display_name", "x"));
        firstLogin("P099", p.at("/data/initial_password").asText(), "Mfa-Brute-2026!!");
        // 每次重新输一次正确口令，再输错 3 次、2 次动态口令：累计 5 次失败即锁定
        for (int wrongCodes : new int[] {3, 2}) {
            JsonNode l = call(post("/auth/login"), null, Map.of("employee_no", "P099", "password", "Mfa-Brute-2026!!"));
            assertThat(l.at("/data/step").asText()).as(l.toString()).isEqualTo("MFA_REQUIRED");
            for (int i = 0; i < wrongCodes; i++) {
                String real = Totp.code(totpSecrets.get("P099"), Totp.stepOf(Instant.now()));
                String wrong = real.equals("000000") ? "111111" : "000000";
                call(post("/auth/mfa/verify"), null, Map.of("ticket", l.at("/data/ticket").asText(), "code", wrong));
            }
        }
        assertThat(call(post("/auth/login"), null, Map.of("employee_no", "P099", "password", "Mfa-Brute-2026!!"))
                .get("code").asText()).isEqualTo("IAM-AUTH-0011");
    }

    JsonNode loginFrom(String ip, String no, String password) throws Exception {
        return call(post("/auth/login").with(r -> {
            r.setRemoteAddr(ip);
            return r;
        }), null, Map.of("employee_no", no, "password", password));
    }

    /** 评审 6.0 第 9 项：三员按“账号 + 来源”计数，外人只能锁住自己的来源；锁定不自动解锁，由安全管理员或应急命令解锁。 */
    @Test
    @Order(21)
    void platformAdminLockoutIsPerSourceAndNeedsUnlock() throws Exception {
        JsonNode acc = call(post("/accounts"), sysAdmin, Map.of("org_id", "PLATFORM", "employee_no", "A009", "display_name", "x"));
        assertThat(acc.get("code").asText()).as(acc.toString()).isEqualTo("OK");
        String a009 = acc.at("/data/account_id").asText();
        firstLogin("A009", acc.at("/data/initial_password").asText(), "Platform-Lock-2026!");
        for (int i = 0; i < 5; i++) {
            loginFrom("203.0.113.7", "A009", "wrong");
        }
        // 攻击来源被锁，正确密码也不行；其他来源照常登录
        assertThat(loginFrom("203.0.113.7", "A009", "Platform-Lock-2026!").get("code").asText()).isEqualTo("IAM-AUTH-0011");
        assertThat(loginFrom("198.51.100.9", "A009", "Platform-Lock-2026!").at("/data/step").asText()).isEqualTo("MFA_REQUIRED");
        // 不自动解锁
        jdbc.update("UPDATE iam_login_source_lock SET locked_at = now() - interval '1 day' WHERE account_id = ?", a009);
        assertThat(loginFrom("203.0.113.7", "A009", "Platform-Lock-2026!").get("code").asText()).isEqualTo("IAM-AUTH-0011");
        // 管理台显示可解锁；安全管理员解锁后恢复
        JsonNode list = call(get("/accounts?org_id=PLATFORM"), secAdmin, null);
        assertThat(list.at("/data").toString()).contains("\"source_locks\":1");
        assertThat(call(post("/accounts/" + a009 + "/unlock"), secAdmin, null).get("code").asText()).isEqualTo("OK");
        assertThat(loginFrom("203.0.113.7", "A009", "Platform-Lock-2026!").at("/data/step").asText()).isEqualTo("MFA_REQUIRED");

        // 分布式猜测：各来源累计达到 4 倍上限时整个账号锁定，不自动解锁；应急命令可解
        for (int i = 0; i < 20; i++) {
            loginFrom("192.0.2." + (i / 4 + 1), "A009", "wrong");
        }
        assertThat(jdbc.queryForObject("SELECT status FROM iam_account WHERE id = ?", String.class, a009)).isEqualTo("LOCKED");
        assertThat(jdbc.queryForObject("SELECT locked_until IS NULL FROM iam_account WHERE id = ?", Boolean.class, a009)).isTrue();
        assertThat(loginFrom("198.51.100.9", "A009", "Platform-Lock-2026!").get("code").asText()).isEqualTo("IAM-AUTH-0011");
        assertThat(com.basira.iam.config.SystemContext.call(() -> accountAdmin.emergencyUnlock("A009"))).isTrue();
        assertThat(loginFrom("198.51.100.9", "A009", "Platform-Lock-2026!").at("/data/step").asText()).isEqualTo("MFA_REQUIRED");
    }

    static byte[] base32(String s) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (char c : s.toCharArray()) {
            buffer = (buffer << 5) | alphabet.indexOf(c);
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >> (bits - 8)) & 0xFF);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }
}
