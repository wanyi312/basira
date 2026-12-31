package com.basira.iam.web;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.security.Permissions;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class MeController {

    public record Me(String accountId, String employeeNo, String displayName, String orgId, String orgName,
                     List<String> roles, List<String> permissions, String delegationGrantId, boolean readOnly,
                     int idleMinutes, Map<String, Object> orgSettings) {
    }

    private final JdbcTemplate jdbc;
    private final com.basira.iam.config.SecurityPolicyStore policies;

    public MeController(JdbcTemplate jdbc, com.basira.iam.config.SecurityPolicyStore policies) {
        this.jdbc = jdbc;
        this.policies = policies;
    }

    /** 前端据此显示菜单和按钮；真正的权限检查在各服务接口上。 */
    @GetMapping("/me")
    public ApiResponse<Me> me() {
        BasiraContext ctx = ContextHolder.require();
        Map<String, Object> a = jdbc.queryForMap("SELECT employee_no, display_name FROM iam_account WHERE id = ?",
                ctx.actorId());
        Map<String, Object> org = jdbc.queryForMap("SELECT name, settings::text AS settings FROM iam_org WHERE id = ?", ctx.orgId());
        String orgName = (String) org.get("name");
        return ApiResponse.ok(new Me(ctx.actorId(), (String) a.get("employee_no"), (String) a.get("display_name"),
                ctx.orgId(), orgName, List.copyOf(new TreeSet<>(ctx.roles())), List.copyOf(new TreeSet<>(ctx.permissions())),
                ctx.isDelegated() ? ctx.delegation().grantId() : null, ctx.isReadOnly(),
                (int) policies.session().idle().toMinutes(), com.basira.iam.org.OrgSettings.parse((String) org.get("settings"))));
    }

    /**
     * 本组织的在用账号（选择审批转交对象等）：只返回编号、工号和姓名，不含联系方式；role 为角色代码时只返回有该角色的账号。
     */
    @GetMapping("/me/colleagues")
    public ApiResponse<List<Map<String, Object>>> colleagues(@RequestParam(required = false) String q,
                                                             @RequestParam(required = false) String role) {
        BasiraContext ctx = requireBizPermission("biz.workbench:read");
        String s = q == null || q.isBlank() ? null : q.strip();
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT a.id, a.employee_no, a.display_name FROM iam_account a
                WHERE a.org_id = ? AND a.account_type = 'ORG' AND a.status = 'ACTIVE' AND a.id <> ?
                  AND (?::text IS NULL OR position(lower(?::text) in lower(a.employee_no || ' ' || a.display_name)) > 0)
                  AND (?::text IS NULL OR EXISTS (SELECT 1 FROM iam_account_role ar JOIN iam_role r ON r.id = ar.role_id
                                                  WHERE ar.account_id = a.id AND r.code = ? AND r.status = 'ACTIVE'))
                ORDER BY a.display_name LIMIT 20""", ctx.orgId(), ctx.actorId(), s, s, role, role));
    }

    /** 跨组织共享报告时可选的接收组织：其他在用的业务组织。 */
    @GetMapping("/me/share-orgs")
    public ApiResponse<List<Map<String, Object>>> shareOrgs() {
        return ApiResponse.ok(jdbc.queryForList(
                "SELECT id, name FROM iam_org WHERE type = 'TENANT' AND status = 'ACTIVE' AND id <> ? ORDER BY name",
                requireBizPermission("biz.report:cross-org-submit").orgId()));
    }

    /**
     * 这两个查询服务于业务服务的功能，权限点属于业务服务（不能用 @RequirePermission 声明在本服务），
     * 按与 @RequirePermission 相同的规则检查：令牌中有该权限点，代管会话还须在代管范围内。
     */
    private static BasiraContext requireBizPermission(String code) {
        BasiraContext ctx = ContextHolder.require();
        if (!ctx.hasPermission(code)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        if (ctx.isDelegated() && !ctx.delegation().allowsResource(Permissions.resourceOf(code))) {
            throw new BasiraException(SdkErrors.DELEGATION_SCOPE);
        }
        return ctx;
    }

    @GetMapping("/me/sessions")
    public ApiResponse<List<Map<String, Object>>> sessions() {
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT id, client_ip, user_agent, created_at, last_active_at, expires_at, delegation_id
                FROM iam_session WHERE account_id = ? AND revoked_at IS NULL AND expires_at > now()
                ORDER BY created_at DESC""", ContextHolder.require().actorId()));
    }
}
