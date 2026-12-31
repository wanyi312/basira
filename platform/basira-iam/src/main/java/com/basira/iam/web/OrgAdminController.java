package com.basira.iam.web;

import com.basira.iam.account.AccountAdminService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.BasiraContext;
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
import org.springframework.web.bind.annotation.RestController;

/** 组织管理员管理本组织（组织取自令牌，不接受参数）。 */
@RestController
public class OrgAdminController {

    public record CreateMember(@NotBlank String employeeNo, @NotBlank String displayName, boolean mfaRequired,
                               String phone, String email) {
    }

    public record RoleIds(List<String> roleIds) {
    }

    private final AccountAdminService accounts;
    private final JdbcTemplate jdbc;
    private final com.basira.iam.account.ContactService contacts;

    public OrgAdminController(AccountAdminService accounts, JdbcTemplate jdbc,
                              com.basira.iam.account.ContactService contacts) {
        this.accounts = accounts;
        this.jdbc = jdbc;
        this.contacts = contacts;
    }

    /** 本组织设置（带默认值）。 */
    @GetMapping("/org/settings")
    @RequirePermission("iam.org-setting:manage")
    public ApiResponse<Map<String, Object>> settings() {
        String org = ContextHolder.require().orgId();
        return ApiResponse.ok(com.basira.iam.org.OrgSettings.parse(
                jdbc.queryForObject("SELECT settings::text FROM iam_org WHERE id = ?", String.class, org)));
    }

    /** 修改本组织设置：只传要改的键。成员下次读取 {@code /me}（登录、刷新页面）时生效。 */
    @PutMapping("/org/settings")
    @RequirePermission("iam.org-setting:manage")
    @Audited(action = "iam.org-setting:manage", objectType = "org", objectId = "#result.data().get('org_id')")
    public ApiResponse<Map<String, Object>> updateSettings(@RequestBody Map<String, Object> changes) {
        String org = ContextHolder.require().orgId();
        String current = jdbc.queryForObject("SELECT settings::text FROM iam_org WHERE id = ? FOR UPDATE", String.class, org);
        Map<String, Object> merged = com.basira.iam.org.OrgSettings.merge(com.basira.iam.org.OrgSettings.parse(current), changes);
        jdbc.update("UPDATE iam_org SET settings = ?::jsonb, updated_at = now() WHERE id = ?",
                com.basira.iam.org.OrgSettings.toJson(merged), org);
        Map<String, Object> out = new java.util.LinkedHashMap<>(merged);
        out.put("org_id", org);
        return ApiResponse.ok(out);
    }

    @PostMapping("/org/accounts")
    @RequirePermission("iam.org-account:create")
    @Audited(action = "iam.org-account:create", objectType = "account", objectId = "#result.data().accountId()")
    public ApiResponse<AccountAdminService.Created> create(@Valid @RequestBody CreateMember r) {
        BasiraContext ctx = ContextHolder.require();
        var contact = com.basira.iam.account.ContactService.normalize(
                new com.basira.iam.account.ContactService.Contact(r.phone(), r.email()));
        AccountAdminService.Created c = accounts.create(ctx.orgId(), r.employeeNo(), r.displayName(), r.mfaRequired(),
                ctx.actorId());
        if (contact.phone() != null || contact.email() != null) {
            contacts.set(c.accountId(), ctx.orgId(), contact);
        }
        return ApiResponse.ok(c);
    }

    @GetMapping("/org/accounts/{id}/contact")
    @RequirePermission("iam.org-account:read")
    @Audited(action = "iam.org-account:contact-read", objectType = "account", objectId = "#id")
    public ApiResponse<com.basira.iam.account.ContactService.Contact> contact(@PathVariable String id) {
        return ApiResponse.ok(contacts.get(id, ContextHolder.require().orgId()));
    }

    @PutMapping("/org/accounts/{id}/contact")
    @RequirePermission("iam.org-account:create")
    @Audited(action = "iam.org-account:contact", objectType = "account", objectId = "#id")
    public ApiResponse<com.basira.iam.account.ContactService.Contact> setContact(
            @PathVariable String id, @RequestBody com.basira.iam.account.ContactService.Contact r) {
        String org = ContextHolder.require().orgId();
        contacts.set(id, org, r);
        return ApiResponse.ok(contacts.get(id, org));
    }

    @GetMapping("/org/accounts")
    @RequirePermission("iam.org-account:read")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT a.id, a.employee_no, a.display_name, a.status, a.last_login_at, a.phone_enc, a.email_enc,
                       coalesce(string_agg(ar.role_id, ',' ORDER BY ar.role_id), '') AS roles
                FROM iam_account a LEFT JOIN iam_account_role ar ON ar.account_id = a.id
                WHERE a.org_id = ? GROUP BY a.id ORDER BY a.employee_no""", ContextHolder.require().orgId())
                .stream().map(OrgAdminController::splitRoles).map(contacts::masked).toList());
    }

    @PostMapping("/org/accounts/{id}/disable")
    @RequirePermission("iam.org-account:disable")
    @Audited(action = "iam.org-account:disable", objectType = "account", objectId = "#id")
    public ApiResponse<Void> disable(@PathVariable String id) {
        accounts.disable(ContextHolder.require(), id, true);
        return ApiResponse.ok(null);
    }

    @PostMapping("/org/accounts/{id}/reset-password")
    @RequirePermission("iam.org-account:reset")
    @Audited(action = "iam.org-account:reset", objectType = "account", objectId = "#id")
    public ApiResponse<Map<String, String>> reset(@PathVariable String id) {
        return ApiResponse.ok(Map.of("initial_password", accounts.resetPassword(ContextHolder.require(), id, true, true)));
    }

    // 本组织角色的查询、自定义角色的维护见 RoleAdminController

    @PutMapping("/org/accounts/{id}/roles")
    @RequirePermission("iam.org-role:grant")
    @Audited(action = "iam.org-role:grant", objectType = "account", objectId = "#id")
    public ApiResponse<Void> grant(@PathVariable String id, @RequestBody RoleIds r) {
        accounts.setOrgRoles(ContextHolder.require(), id, r.roleIds());
        return ApiResponse.ok(null);
    }

    /** JDBC 数组无法直接序列化成 JSON：聚合成逗号分隔再拆成列表（角色 ID 不含逗号）。 */
    private static Map<String, Object> splitRoles(Map<String, Object> row) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(row);
        String s = (String) m.get("roles");
        m.put("roles", s == null || s.isEmpty() ? List.of() : List.of(s.split(",")));
        return m;
    }
}
