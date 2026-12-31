package com.basira.iam.web;

import com.basira.iam.client.ServiceClientService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 服务凭据管理（2026-12-17）。系统管理员：创建、轮换密钥、停用、启用（{@code iam.service-client:manage}）；
 * 安全管理员：设置权限点（{@code iam.service-client:grant}）。两者都能查看。
 */
@RestController
public class ServiceClientController {

    public record Create(String id, String description) {
    }

    public record Rotate(Integer graceHours) {
    }

    public record Permissions(int expectedVersion, List<String> permissions) {
    }

    private final ServiceClientService clients;

    public ServiceClientController(ServiceClientService clients) {
        this.clients = clients;
    }

    @GetMapping("/service-clients")
    @RequirePermission({"iam.service-client:manage", "iam.service-client:grant"})
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(clients.list());
    }

    @GetMapping("/service-clients/{id}")
    @RequirePermission({"iam.service-client:manage", "iam.service-client:grant"})
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(clients.get(id));
    }

    /** 创建后没有任何权限点，由安全管理员授予。密钥只返回这一次。 */
    @PostMapping("/service-clients")
    @RequirePermission("iam.service-client:manage")
    @Audited(action = "iam.service-client:manage", objectType = "service_client", objectId = "#r.id()")
    public ApiResponse<ServiceClientService.Secret> create(@RequestBody Create r) {
        return ApiResponse.ok(clients.create(r.id(), r.description()));
    }

    @PostMapping("/service-clients/{id}/rotate-secret")
    @RequirePermission("iam.service-client:manage")
    @Audited(action = "iam.service-client:manage", objectType = "service_client", objectId = "#id")
    public ApiResponse<ServiceClientService.Secret> rotate(@PathVariable String id, @RequestBody(required = false) Rotate r) {
        return ApiResponse.ok(clients.rotate(id, r == null || r.graceHours() == null ? 24 : r.graceHours()));
    }

    @PostMapping("/service-clients/{id}/disable")
    @RequirePermission("iam.service-client:manage")
    @Audited(action = "iam.service-client:manage", objectType = "service_client", objectId = "#id")
    public ApiResponse<Map<String, Object>> disable(@PathVariable String id) {
        return ApiResponse.ok(clients.setStatus(id, false));
    }

    @PostMapping("/service-clients/{id}/enable")
    @RequirePermission("iam.service-client:manage")
    @Audited(action = "iam.service-client:manage", objectType = "service_client", objectId = "#id")
    public ApiResponse<Map<String, Object>> enable(@PathVariable String id) {
        return ApiResponse.ok(clients.setStatus(id, true));
    }

    @PutMapping("/service-clients/{id}/permissions")
    @RequirePermission("iam.service-client:grant")
    @Audited(action = "iam.service-client:grant", objectType = "service_client", objectId = "#id")
    public ApiResponse<Map<String, Object>> permissions(@PathVariable String id, @RequestBody Permissions r) {
        return ApiResponse.ok(clients.setPermissions(id, r.expectedVersion(), r.permissions()));
    }
}
