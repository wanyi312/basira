package com.basira.ntf.web;

import com.basira.ntf.grant.GrantService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import jakarta.validation.constraints.NotEmpty;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 跨组织授权（《通知交付服务详细设计》5.2）。 */
@RestController
public class GrantController {

    public record Recipients(@NotEmpty List<String> accountIds) {
    }

    public record Revoke(String reason) {
    }

    private final GrantService grants;

    public GrantController(GrantService grants) {
        this.grants = grants;
    }

    @GetMapping("/grants")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(defaultValue = "in") String direction) {
        return ApiResponse.ok(grants.list(ContextHolder.require(), direction));
    }

    @PostMapping("/grants/{id}/recipients")
    @RequirePermission("ntf.grant:assign")
    @Audited(action = "ntf.grant:assign", objectType = "grant", objectId = "#id")
    public ApiResponse<Map<String, Integer>> assign(@PathVariable String id,
                                                    @jakarta.validation.Valid @RequestBody Recipients r) {
        return ApiResponse.ok(Map.of("added", grants.assign(ContextHolder.require(), id, r.accountIds())));
    }

    @PostMapping("/grants/{id}/revoke")
    @RequirePermission("ntf.grant:revoke")
    @Audited(action = "ntf.grant:revoke", objectType = "grant", objectId = "#id")
    public ApiResponse<Void> revoke(@PathVariable String id, @RequestBody(required = false) Revoke r) {
        grants.revoke(ContextHolder.require(), id, r == null ? null : r.reason());
        return ApiResponse.ok(null);
    }

    /** 在线查看快照；返回水印文字，由前端叠加显示。 */
    @GetMapping("/grants/{id}/report")
    public ApiResponse<Map<String, Object>> report(@PathVariable String id) {
        GrantService.View v = grants.view(ContextHolder.require(), id, false);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("snapshot", v.snapshot());
        out.put("watermark", v.watermark());
        return ApiResponse.ok(out);
    }

    @GetMapping("/grants/{id}/report.pdf")
    public ResponseEntity<byte[]> pdf(@PathVariable String id) {
        GrantService.View v = grants.view(ContextHolder.require(), id, true);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(id + ".pdf").build().toString())
                .body(v.pdf());
    }

    /** 业务服务提供快照前反查授权（只接受业务服务的服务令牌，X-Basira-Org-Id 为报告所属组织）。 */
    @GetMapping("/internal/grants/{id}")
    @ServiceOnly
    public ApiResponse<Map<String, Object>> check(@PathVariable String id, @RequestParam("report_id") String reportId) {
        String caller = ContextHolder.require().actorId();
        if (!"svc:basira-biz".equals(caller)) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.sdk.core.error.SdkErrors.PERMISSION_DENIED);
        }
        return ApiResponse.ok(Map.of("valid", grants.isValid(id, reportId)));
    }

}
