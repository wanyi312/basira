package com.basira.model.web;

import com.basira.model.org.OrgExternalService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 组织外部处理开关（第 8 章）。GET 接受两个权限点中的任一个，在服务中检查。 */
@RestController
public class OrgExternalController {

    private final OrgExternalService service;

    public OrgExternalController(OrgExternalService service) {
        this.service = service;
    }

    @GetMapping("/org-external")
    public ApiResponse<Map<String, Object>> view() {
        return ApiResponse.ok(service.view());
    }

    @RequirePermission(OrgExternalService.REQUEST)
    @PostMapping("/org-external:request")
    @Audited(action = "me.org-external:request", objectType = "org", objectId = "#result.data['org_id']", sensitive = true)
    public ApiResponse<Map<String, Object>> request(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.request(body));
    }

    @RequirePermission(OrgExternalService.REQUEST)
    @PostMapping("/org-external:disable")
    @Audited(action = "me.org-external:disable", objectType = "org", objectId = "#result.data['org_id']", sensitive = true)
    public ApiResponse<Map<String, Object>> disable(@RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(service.disable(body == null ? Map.of() : body));
    }

    @RequirePermission(OrgExternalService.APPROVE)
    @PostMapping("/org-external/{orgId}/approve")
    @Audited(action = "me.org-external:approve", objectType = "org", objectId = "#orgId", sensitive = true)
    public ApiResponse<Map<String, Object>> approve(@PathVariable String orgId, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.decide(orgId, true, body));
    }

    @RequirePermission(OrgExternalService.APPROVE)
    @PostMapping("/org-external/{orgId}/reject")
    @Audited(action = "me.org-external:reject", objectType = "org", objectId = "#orgId", sensitive = true)
    public ApiResponse<Map<String, Object>> reject(@PathVariable String orgId, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(service.decide(orgId, false, body));
    }
}
