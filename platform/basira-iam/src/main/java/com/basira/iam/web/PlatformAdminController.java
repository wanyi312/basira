package com.basira.iam.web;

import com.basira.iam.account.AccountAdminService;
import com.basira.iam.account.ContactService;
import com.basira.iam.auth.SessionService;
import com.basira.iam.org.OrgService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 平台三员的管理接口。 */
@RestController
public class PlatformAdminController {

    public record CreateOrg(@NotBlank String name) {
    }

    public record CreateAccount(@NotBlank String orgId, @NotBlank String employeeNo, @NotBlank String displayName,
                                boolean mfaRequired, String phone, String email) {
    }

    public record RevokeAll(String reason, String orgId) {
    }

    public record PlatformRoleBody(String role) {
    }

    public record AccountIds(List<String> accountIds) {
    }

    public record Decision(boolean approve) {
    }

    private final OrgService orgs;
    private final AccountAdminService accounts;
    private final SessionService sessions;
    private final JdbcTemplate jdbc;
    private final ContactService contacts;
    private final com.basira.iam.account.CredentialResetService resets;

    public PlatformAdminController(OrgService orgs, AccountAdminService accounts, SessionService sessions,
                                   JdbcTemplate jdbc, ContactService contacts,
                                   com.basira.iam.account.CredentialResetService resets) {
        this.resets = resets;
        this.orgs = orgs;
        this.accounts = accounts;
        this.sessions = sessions;
        this.jdbc = jdbc;
        this.contacts = contacts;
    }

    @PostMapping("/orgs")
    @RequirePermission("iam.org:create")
    @Audited(action = "iam.org:create", objectType = "org", objectId = "#result.data().id()")
    public ApiResponse<OrgService.Org> createOrg(@Valid @RequestBody CreateOrg r) {
        return ApiResponse.ok(orgs.create(r.name(), ContextHolder.require().actorId()));
    }

    @GetMapping("/orgs")
    @RequirePermission("iam.org:read")
    public ApiResponse<List<OrgService.Org>> listOrgs() {
        return ApiResponse.ok(orgs.list());
    }

    @PostMapping("/orgs/{id}/disable")
    @RequirePermission("iam.org:disable")
    @Audited(action = "iam.org:disable", objectType = "org", objectId = "#id")
    public ApiResponse<OrgService.Org> disableOrg(@PathVariable String id) {
        List<String> sids = jdbc.queryForList("""
                SELECT s.id FROM iam_session s JOIN iam_account a ON a.id = s.account_id
                WHERE a.org_id = ? AND s.revoked_at IS NULL""", String.class, id);
        return ApiResponse.ok(orgs.disable(id, sids, sid -> sessions.revoke(sid, "ORG_DISABLED")));
    }

    /** 归档已停用的组织（不可恢复）。数据保留，各服务收到 {@code iam.org.archived} 后清理检索和图谱投影。 */
    @PostMapping("/orgs/{id}/archive")
    @RequirePermission("iam.org:disable")
    @Audited(action = "iam.org:archive", objectType = "org", objectId = "#id", sensitive = true)
    public ApiResponse<OrgService.Org> archiveOrg(@PathVariable String id) {
        return ApiResponse.ok(orgs.archive(id));
    }

    @PostMapping("/accounts")
    @RequirePermission("iam.account:create")
    @Audited(action = "iam.account:create", objectType = "account", objectId = "#result.data().accountId()")
    public ApiResponse<AccountAdminService.Created> createAccount(@Valid @RequestBody CreateAccount r) {
        ContactService.Contact contact = ContactService.normalize(new ContactService.Contact(r.phone(), r.email()));
        AccountAdminService.Created c = accounts.create(r.orgId(), r.employeeNo(), r.displayName(), r.mfaRequired(),
                ContextHolder.require().actorId());
        if (contact.phone() != null || contact.email() != null) {
            contacts.set(c.accountId(), null, contact);
        }
        return ApiResponse.ok(c);
    }

    @GetMapping("/accounts")
    @RequirePermission("iam.account:read")
    public ApiResponse<List<Map<String, Object>>> listAccounts(@RequestParam(required = false) String orgId) {
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT a.id, a.org_id, a.employee_no, a.display_name, a.account_type, a.status, a.last_login_at, a.phone_enc,
                  a.email_enc, EXISTS (SELECT 1 FROM iam_account_role ar WHERE ar.account_id = a.id
                    AND ar.role_id = a.org_id || ':ORG_ADMIN') AS org_admin,
                  (SELECT count(*) FROM iam_login_source_lock l WHERE l.account_id = a.id AND l.locked_at IS NOT NULL) AS source_locks
                FROM iam_account a WHERE (?::text IS NULL OR a.org_id = ?) ORDER BY a.employee_no LIMIT 500""", orgId, orgId)
                .stream().map(contacts::masked).toList());
    }

    /** 查看联系方式明文（单独记审计）。 */
    @GetMapping("/accounts/{id}/contact")
    @RequirePermission("iam.account:contact")
    @Audited(action = "iam.account:contact-read", objectType = "account", objectId = "#id")
    public ApiResponse<ContactService.Contact> contact(@PathVariable String id) {
        return ApiResponse.ok(contacts.get(id, null));
    }

    @PutMapping("/accounts/{id}/contact")
    @RequirePermission("iam.account:contact")
    @Audited(action = "iam.account:contact", objectType = "account", objectId = "#id")
    public ApiResponse<ContactService.Contact> setContact(@PathVariable String id, @RequestBody ContactService.Contact r) {
        contacts.set(id, null, r);
        return ApiResponse.ok(contacts.get(id, null));
    }

    @PostMapping("/accounts/{id}/disable")
    @RequirePermission("iam.account:disable")
    @Audited(action = "iam.account:disable", objectType = "account", objectId = "#id")
    public ApiResponse<Void> disable(@PathVariable String id) {
        accounts.disable(ContextHolder.require(), id, false);
        return ApiResponse.ok(null);
    }

    @PostMapping("/accounts/{id}/unlock")
    @RequirePermission("iam.account:unlock")
    @Audited(action = "iam.account:unlock", objectType = "account", objectId = "#id")
    public ApiResponse<Void> unlock(@PathVariable String id) {
        accounts.unlock(id);
        return ApiResponse.ok(null);
    }

    /**
     * 申请重置管理员的密码和双因素（评审 Z05：须第二人确认）。原因取自操作原因（X-Operation-Reason），必填。
     * 返回申请；确认后由申请人调用 execute 得到一次性密码。
     */
    @PostMapping("/accounts/{id}/reset-mfa")
    @RequirePermission("iam.mfa:reset-admin")
    @Audited(action = "iam.mfa:reset-request", objectType = "account", objectId = "#id")
    public ApiResponse<Map<String, Object>> resetAdmin(@PathVariable String id) {
        return ApiResponse.ok(resets.request(ContextHolder.require(), id, com.basira.sdk.context.OperationReason.current()));
    }

    @GetMapping("/accounts/credential-resets")
    @RequirePermission({"iam.mfa:reset-admin", "iam.mfa:reset-confirm"})
    public ApiResponse<List<Map<String, Object>>> credentialResets() {
        return ApiResponse.ok(resets.list());
    }

    @PostMapping("/accounts/credential-resets/{id}/decide")
    @RequirePermission("iam.mfa:reset-confirm")
    @Audited(action = "iam.mfa:reset-confirm", objectType = "credential-reset", objectId = "#id")
    public ApiResponse<Map<String, Object>> decideReset(@PathVariable String id, @RequestBody Decision d) {
        return ApiResponse.ok(resets.decide(ContextHolder.require(), id, d.approve()));
    }

    @PostMapping("/accounts/credential-resets/{id}/execute")
    @RequirePermission("iam.mfa:reset-admin")
    @Audited(action = "iam.mfa:reset-admin", objectType = "credential-reset", objectId = "#id")
    public ApiResponse<Map<String, String>> executeReset(@PathVariable String id) {
        return ApiResponse.ok(Map.of("initial_password", resets.execute(ContextHolder.require(), id)));
    }

    @PostMapping("/accounts/credential-resets/{id}/cancel")
    @RequirePermission("iam.mfa:reset-admin")
    @Audited(action = "iam.mfa:reset-cancel", objectType = "credential-reset", objectId = "#id")
    public ApiResponse<Map<String, Object>> cancelReset(@PathVariable String id) {
        return ApiResponse.ok(resets.cancel(ContextHolder.require(), id));
    }

    @PutMapping("/accounts/{id}/platform-roles")
    @RequirePermission("iam.role:grant-platform")
    @Audited(action = "iam.role:grant-platform", objectType = "account", objectId = "#id")
    public ApiResponse<Void> platformRole(@PathVariable String id, @RequestBody PlatformRoleBody r) {
        accounts.setPlatformRole(ContextHolder.require(), id, r.role());
        return ApiResponse.ok(null);
    }

    @PutMapping("/orgs/{id}/org-admins")
    @RequirePermission("iam.role:grant-platform")
    @Audited(action = "iam.role:grant-platform", objectType = "org", objectId = "#id")
    public ApiResponse<Void> orgAdmins(@PathVariable String id, @RequestBody AccountIds r) {
        accounts.setOrgAdmins(ContextHolder.require(), id, r.accountIds());
        return ApiResponse.ok(null);
    }

    /** 设置公共数据管理员（完整列表）。账号由系统管理员在 PUBLIC 组织中创建，角色由安全管理员授予。 */
    @PutMapping("/public-curators")
    @RequirePermission("iam.role:grant-platform")
    @Audited(action = "iam.role:grant-platform", objectType = "org", objectId = "'PUBLIC'")
    public ApiResponse<Void> publicCurators(@RequestBody AccountIds r) {
        accounts.setPublicCurators(ContextHolder.require(), r.accountIds());
        return ApiResponse.ok(null);
    }

    /** 某账号当前有效的会话（安全管理员强制下线前查看）。 */
    @GetMapping("/sessions")
    @RequirePermission("iam.session:revoke")
    public ApiResponse<List<Map<String, Object>>> sessions(@RequestParam("account_id") String accountId) {
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT id, account_id, client_ip, user_agent, created_at, last_active_at, expires_at, delegation_id
                FROM iam_session WHERE account_id = ? AND revoked_at IS NULL AND expires_at > now()
                ORDER BY created_at DESC""", accountId));
    }

    /**
     * 吊销全部会话（Redis 数据丢失、怀疑令牌泄露时使用）：所有人（或某组织的所有人）重新登录。操作人自己的会话保留。
     */
    @PostMapping("/sessions/revoke-all")
    @RequirePermission("iam.session:revoke-all")
    @Audited(action = "iam.session:revoke-all", objectType = "org", objectId = "#r.orgId() ?: 'ALL'")
    public ApiResponse<Map<String, Object>> revokeAll(@RequestBody RevokeAll r) {
        String reason = r == null || r.reason() == null ? "" : r.reason().trim();
        if (reason.isEmpty() || reason.length() > 200) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.sdk.core.error.SdkErrors.VALIDATION,
                    com.basira.sdk.core.error.Msg.of("iam.session.reason_required"));
        }
        String org = r.orgId() == null || r.orgId().isBlank() ? null : orgs.get(r.orgId().trim()).id();
        int n = sessions.revokeEverything(org, ContextHolder.require().sessionId(), "ADMIN_REVOKE_ALL");
        return ApiResponse.ok(Map.of("revoked", n, "scope", org == null ? "ALL" : org));
    }

    @PostMapping("/sessions/{sid}/revoke")
    @RequirePermission("iam.session:revoke")
    @Audited(action = "iam.session:revoke", objectType = "session", objectId = "#sid")
    public ApiResponse<Boolean> revoke(@PathVariable String sid) {
        return ApiResponse.ok(sessions.revoke(sid, "ADMIN_REVOKED"));
    }
}
