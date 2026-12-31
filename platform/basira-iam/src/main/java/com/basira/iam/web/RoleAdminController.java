package com.basira.iam.web;

import com.basira.iam.permission.RoleAdminService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.web.ApiResponse;
import com.basira.sdk.security.RequirePermission;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 权限点目录、角色模板（安全管理员，{@code iam.role-template:manage}）和本组织角色（组织管理员，{@code iam.org-role:manage}）。
 * 规则见 {@link RoleAdminService}。
 */
@RestController
public class RoleAdminController {

    private final RoleAdminService roles;

    public RoleAdminController(RoleAdminService roles) {
        this.roles = roles;
    }

    // ---------------------------------------------------------------- 平台：权限点、角色模板

    @GetMapping("/permissions")
    @RequirePermission("iam.role-template:manage")
    public ApiResponse<List<Map<String, Object>>> permissions() {
        return ApiResponse.ok(roles.permissions());
    }

    @GetMapping("/role-templates")
    @RequirePermission("iam.role-template:manage")
    public ApiResponse<List<Map<String, Object>>> templates() {
        return ApiResponse.ok(roles.templates());
    }

    @GetMapping("/role-templates/{id}")
    @RequirePermission("iam.role-template:manage")
    public ApiResponse<Map<String, Object>> template(@PathVariable String id) {
        return ApiResponse.ok(roles.template(id));
    }

    @PutMapping("/role-templates/{id}")
    @RequirePermission("iam.role-template:manage")
    @Audited(action = "iam.role-template:update", objectType = "role_template", objectId = "#id")
    public ApiResponse<Map<String, Object>> updateTemplate(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(roles.updateTemplate(ContextHolder.require(), id, body));
    }

    // ---------------------------------------------------------------- 组织：本组织角色、自定义角色

    /** 能放进自定义角色的权限点（SoD-6）。 */
    @GetMapping("/org/permissions")
    @RequirePermission("iam.org-role:manage")
    public ApiResponse<List<Map<String, Object>>> grantable() {
        return ApiResponse.ok(roles.orgGrantablePermissions());
    }

    @GetMapping("/org/roles")
    @RequirePermission("iam.org-role:manage")
    public ApiResponse<List<Map<String, Object>>> orgRoles() {
        return ApiResponse.ok(roles.orgRoles(ContextHolder.require().orgId()));
    }

    @GetMapping("/org/roles/{id}")
    @RequirePermission("iam.org-role:manage")
    public ApiResponse<Map<String, Object>> orgRole(@PathVariable String id) {
        return ApiResponse.ok(roles.orgRole(ContextHolder.require().orgId(), id));
    }

    @PostMapping("/org/roles")
    @RequirePermission("iam.org-role:manage")
    @Audited(action = "iam.org-role:create", objectType = "role", objectId = "#result.data()['id']")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(roles.createCustom(ContextHolder.require(), body));
    }

    @PutMapping("/org/roles/{id}")
    @RequirePermission("iam.org-role:manage")
    @Audited(action = "iam.org-role:update", objectType = "role", objectId = "#id")
    public ApiResponse<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(roles.updateCustom(ContextHolder.require(), id, body));
    }
}
