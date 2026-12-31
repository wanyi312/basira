package com.basira.iam.web;

import com.basira.iam.auth.TokenService;
import com.basira.iam.domain.IamErrors;
import com.basira.iam.permission.PermissionRegistry;
import com.basira.sdk.context.ContextHolder;
import com.basira.iam.client.ServiceClientService;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.security.PermissionDeclaration;
import com.basira.sdk.security.PermissionSnapshot;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 服务间接口：只接受服务令牌（service-token 本身除外，它用客户端凭据换令牌）。 */
@RestController
public class InternalController {

    public record ClientCredentials(String clientId, String clientSecret) {
    }

    public record Registration(List<PermissionDeclaration> permissions) {
    }

    private final JdbcTemplate jdbc;
    private final ServiceClientService clients;
    private final TokenService tokens;
    private final PermissionRegistry registry;

    public InternalController(JdbcTemplate jdbc, ServiceClientService clients, TokenService tokens,
                              PermissionRegistry registry) {
        this.jdbc = jdbc;
        this.clients = clients;
        this.tokens = tokens;
        this.registry = registry;
    }

    @PostMapping("/internal/service-token")
    public ApiResponse<TokenService.AccessToken> serviceToken(@RequestBody ClientCredentials c) {
        ServiceClientService.Verified v = clients.verify(c.clientId(), c.clientSecret())
                .orElseThrow(() -> new BasiraException(IamErrors.BAD_CLIENT));
        return ApiResponse.ok(tokens.serviceToken(v.clientId(), v.permissions()));
    }

    @PostMapping("/internal/permissions/register")
    @ServiceOnly
    public ApiResponse<Map<String, Long>> register(@RequestBody Registration r) {
        String service = ContextHolder.require().actorId().replaceFirst("^svc:", "");
        return ApiResponse.ok(Map.of("snapshot_version", registry.register(service, r.permissions())));
    }

    @GetMapping("/internal/permission-snapshot")
    @ServiceOnly
    public ApiResponse<PermissionSnapshot> snapshot(@RequestParam(name = "since_version", defaultValue = "0") long since) {
        return ApiResponse.ok(registry.snapshotSince(since));
    }

    @GetMapping("/internal/accounts/{id}/authz")
    @ServiceOnly
    public ApiResponse<Map<String, Object>> authz(@PathVariable String id) {
        List<Map<String, Object>> r = jdbc.queryForList(
                "SELECT authz_version, status FROM iam_account WHERE id = ?", id);
        return ApiResponse.ok(r.isEmpty() ? Map.of("authz_version", -1, "status", "NOT_FOUND") : r.get(0));
    }

    /** 状态正常的组织（租户组织和 PUBLIC），用于各服务按组织执行的定时任务（如待办对账）。 */
    @GetMapping("/internal/orgs")
    @ServiceOnly
    public ApiResponse<List<Map<String, Object>>> orgs() {
        return ApiResponse.ok(jdbc.queryForList(
                "SELECT id, type, name FROM iam_org WHERE status = 'ACTIVE' AND type IN ('TENANT', 'PUBLIC') ORDER BY id"));
    }

    /**
     * 状态正常的账号：按组织（可再按角色编码）查询，用于审批候选人、通知收件人；或按 ID 查询（逗号分隔，最多 500 个），
     * 用于校验收件人所在组织、生成水印。
     */
    @GetMapping("/internal/accounts")
    @ServiceOnly
    public ApiResponse<List<Map<String, Object>>> accounts(@RequestParam(name = "org_id", required = false) String orgId,
                                                           @RequestParam(name = "role_code", required = false) String role,
                                                           @RequestParam(name = "ids", required = false) String ids,
                                                           @RequestParam(name = "permissions", required = false) String permissions) {
        if (ids != null) {
            List<String> list = Arrays.stream(ids.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                    .distinct().limit(500).toList();
            if (list.isEmpty()) {
                return ApiResponse.ok(List.of());
            }
            return ApiResponse.ok(jdbc.queryForList("""
                    SELECT a.id, a.org_id, a.employee_no, a.display_name FROM iam_account a
                    WHERE a.id = ANY (?) AND a.status = 'ACTIVE' ORDER BY a.employee_no""",
                    (Object) list.toArray(String[]::new)));
        }
        if (orgId == null) {
            throw new BasiraException(com.basira.sdk.core.error.SdkErrors.VALIDATION,
                    com.basira.sdk.core.error.Msg.of("iam.internal.accounts_query"));
        }
        // permissions：账号（经任一状态正常的角色）必须持有全部这些权限点，例如审批候选人须能审批、能阅读审批对象（评审 Z28）
        String[] perms = permissions == null ? new String[0] : Arrays.stream(permissions.split(","))
                .map(String::trim).filter(x -> !x.isEmpty()).distinct().limit(20).toArray(String[]::new);
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT a.id, a.org_id, a.employee_no, a.display_name FROM iam_account a
                WHERE a.org_id = ? AND a.status = 'ACTIVE'
                  AND (?::text IS NULL OR EXISTS (SELECT 1 FROM iam_account_role ar JOIN iam_role r ON r.id = ar.role_id
                       WHERE ar.account_id = a.id AND r.code = ? AND r.status = 'ACTIVE'))
                  AND NOT EXISTS (SELECT 1 FROM unnest(?::varchar[]) need(code) WHERE NOT EXISTS (
                       SELECT 1 FROM iam_account_role ar JOIN iam_role r ON r.id = ar.role_id AND r.status = 'ACTIVE'
                       JOIN iam_role_permission rp ON rp.role_id = r.id
                       WHERE ar.account_id = a.id AND rp.permission_code = need.code))
                ORDER BY a.employee_no""", orgId, role, role, perms));
    }

    /**
     * 角色的状态、权限点和持有人数（评审 Z28：保存审批流程时校验节点角色）。有 {@code org_id} 时查该组织的角色，
     * 没有时查角色模板（平台流程模板用；持有人数为空）。不存在的编码不在结果中。
     */
    @GetMapping("/internal/roles")
    @ServiceOnly
    public ApiResponse<List<Map<String, Object>>> roles(@RequestParam(name = "org_id", required = false) String orgId,
                                                        @RequestParam(name = "codes") String codes) {
        String[] list = Arrays.stream(codes.split(",")).map(String::trim).filter(x -> !x.isEmpty()).distinct().limit(50)
                .toArray(String[]::new);
        if (orgId != null) {
            return ApiResponse.ok(jdbc.queryForList("""
                    SELECT r.code, r.status,
                      coalesce((SELECT array_agg(rp.permission_code ORDER BY rp.permission_code) FROM iam_role_permission rp
                                WHERE rp.role_id = r.id), '{}') AS permissions,
                      (SELECT count(*) FROM iam_account_role ar JOIN iam_account a ON a.id = ar.account_id
                       WHERE ar.role_id = r.id AND a.status = 'ACTIVE') AS holders
                    FROM iam_role r WHERE r.org_id = ? AND r.code = ANY (?) ORDER BY r.code""", orgId, list)
                    .stream().map(InternalController::roleRow).toList());
        }
        return ApiResponse.ok(jdbc.queryForList("""
                SELECT t.code, 'ACTIVE' AS status,
                  coalesce((SELECT array_agg(tp.permission_code ORDER BY tp.permission_code) FROM iam_role_template_permission tp
                            WHERE tp.template_id = t.id), '{}') AS permissions
                FROM iam_role_template t WHERE t.code = ANY (?) ORDER BY t.code""", (Object) list)
                .stream().map(InternalController::roleRow).toList());
    }

    private static Map<String, Object> roleRow(Map<String, Object> r) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(r);
        if (r.get("permissions") instanceof java.sql.Array a) {
            try {
                m.put("permissions", List.of((Object[]) a.getArray()));
            } catch (java.sql.SQLException e) {
                throw new IllegalStateException(e);
            }
        }
        return m;
    }
}
