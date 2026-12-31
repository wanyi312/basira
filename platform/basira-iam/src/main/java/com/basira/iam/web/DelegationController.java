package com.basira.iam.web;

import com.basira.iam.auth.AuthService;
import com.basira.iam.delegation.DelegationService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class DelegationController {

    public record RequestBody_(String targetOrgId, String reason, List<String> resources, Boolean readOnly,
                               Integer durationMinutes) {
    }

    public record Decision(boolean approve) {
    }

    private final DelegationService delegations;

    public DelegationController(DelegationService delegations) {
        this.delegations = delegations;
    }

    /** 列表（按调用人的权限过滤，见 DelegationService.list）。 */
    @org.springframework.web.bind.annotation.GetMapping("/delegations")
    public ApiResponse<java.util.List<java.util.Map<String, Object>>> list() {
        return ApiResponse.ok(delegations.list(ContextHolder.require()));
    }

    @PostMapping("/delegations")
    @RequirePermission("iam.delegation:request")
    @Audited(action = "iam.delegation:request", objectType = "delegation", objectId = "#result.data().id()")
    public ApiResponse<DelegationService.Grant> request(@RequestBody RequestBody_ r) {
        return ApiResponse.ok(delegations.request(ContextHolder.require(), r.targetOrgId(), r.reason(), r.resources(),
                r.readOnly() == null || r.readOnly(), r.durationMinutes() == null ? 60 : r.durationMinutes()));
    }

    @PostMapping("/delegations/{id}/review")
    @RequirePermission("iam.delegation:review")
    @Audited(action = "iam.delegation:review", objectType = "delegation", objectId = "#id")
    public ApiResponse<DelegationService.Grant> review(@PathVariable String id, @RequestBody Decision d) {
        return ApiResponse.ok(delegations.review(ContextHolder.require(), id, d.approve()));
    }

    @PostMapping("/delegations/{id}/approve")
    @RequirePermission("iam.delegation:approve")
    @Audited(action = "iam.delegation:approve", objectType = "delegation", objectId = "#id")
    public ApiResponse<DelegationService.Grant> approve(@PathVariable String id, @RequestBody Decision d) {
        return ApiResponse.ok(delegations.orgDecision(ContextHolder.require(), id, d.approve()));
    }

    /** 撤销或撤回：权限在服务层按角色判断（申请人、安全管理员、目标组织管理员）。 */
    @PostMapping("/delegations/{id}/revoke")
    @Audited(action = "iam.delegation.ended", objectType = "delegation", objectId = "#id", sensitive = true)
    public ApiResponse<DelegationService.Grant> revoke(@PathVariable String id) {
        return ApiResponse.ok(delegations.end(ContextHolder.require(), id));
    }

    @PostMapping("/delegations/{id}/token")
    @RequirePermission("iam.delegation:request")
    @Audited(action = "iam.delegation.entered", objectType = "delegation", objectId = "#id", sensitive = true)
    public ApiResponse<AuthService.Tokens> enter(@PathVariable String id, HttpServletRequest req) {
        return ApiResponse.ok(delegations.enter(ContextHolder.require(), id, req.getRemoteAddr(), req.getHeader("User-Agent")));
    }
}
