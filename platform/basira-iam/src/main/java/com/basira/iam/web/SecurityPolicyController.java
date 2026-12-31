package com.basira.iam.web;

import com.basira.iam.config.SecurityPolicyAdmin;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 安全策略（安全管理员）：密码、登录失败锁定、会话。返回中的 {@code limits} 为各字段允许的范围。 */
@RestController
public class SecurityPolicyController {

    private final SecurityPolicyAdmin policies;

    public SecurityPolicyController(SecurityPolicyAdmin policies) {
        this.policies = policies;
    }

    @GetMapping("/security-policies")
    @RequirePermission("iam.policy:manage")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(policies.list());
    }

    @GetMapping("/security-policies/{key}")
    @RequirePermission("iam.policy:manage")
    public ApiResponse<Map<String, Object>> get(@PathVariable String key) {
        return ApiResponse.ok(policies.get(key));
    }

    @PutMapping("/security-policies/{key}")
    @RequirePermission("iam.policy:manage")
    @Audited(action = "iam.policy:manage", objectType = "security_policy", objectId = "#key")
    public ApiResponse<Map<String, Object>> update(@PathVariable String key, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(policies.update(ContextHolder.require(), key, body));
    }
}
