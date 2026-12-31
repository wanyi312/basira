package com.basira.biz.web;

import com.basira.biz.publicgraph.PublicGraphService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 公共图谱：组织提交错误报告；公共数据管理员的修正与报告处理（8.2）。 */
@RestController
public class PublicGraphController {

    private final PublicGraphService pub;

    public PublicGraphController(PublicGraphService pub) {
        this.pub = pub;
    }

    @RequirePermission(PublicGraphService.REPORT)
    @PostMapping("/public-graph/issues")
    @Audited(action = "biz.public-graph:report-issue", objectType = "public_issue", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> report(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pub.reportIssue(body));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @GetMapping("/admin/public-graph/issues")
    public ApiResponse<List<Map<String, Object>>> issues(@RequestParam(required = false) String status) {
        return ApiResponse.ok(pub.issues(status));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @PostMapping("/admin/public-graph/issues/{id}:handle")
    @Audited(action = "biz.public-graph:handle-issue", objectType = "public_issue", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> handle(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pub.handleIssue(id, body));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @PostMapping("/admin/public-graph/entities/{id}:merge")
    @Audited(action = "biz.public-graph:merge", objectType = "entity", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> merge(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                  @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(pub.merge(id, body, key));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @GetMapping("/admin/public-graph/entities/{id}/merges")
    public ApiResponse<List<Map<String, Object>>> merges(@PathVariable String id) {
        return ApiResponse.ok(pub.merges(id));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @PostMapping("/admin/public-graph/entities/{id}:split")
    @Audited(action = "biz.public-graph:split", objectType = "entity", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> split(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                  @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(pub.split(id, body, key));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @GetMapping("/admin/public-graph/resolve")
    public ApiResponse<List<Map<String, Object>>> resolve(@RequestParam String names) {
        return ApiResponse.ok(pub.resolve(names));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @GetMapping("/admin/public-graph/entities")
    public ApiResponse<Map<String, Object>> entities(@RequestParam(required = false) String q,
                                                     @RequestParam(required = false) String type,
                                                     @RequestParam(defaultValue = "0") int offset,
                                                     @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(pub.entities(q, type, offset, limit));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @PostMapping("/admin/public-graph/subgraph")
    public ApiResponse<Map<String, Object>> subgraph(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(pub.subgraph(body));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @GetMapping("/admin/public-graph/entities/{id}/property-values")
    public ApiResponse<List<Map<String, Object>>> propertyValueList(@PathVariable String id,
                                                                    @RequestParam(name = "include_retracted", required = false) boolean includeRetracted) {
        return ApiResponse.ok(pub.propertyValueList(id, includeRetracted));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @PostMapping("/admin/public-graph/entities/{id}/property-values")
    @Audited(action = "biz.public-graph:property-values", objectType = "entity", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> propertyValues(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                           @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(pub.propertyValues(id, body, key));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @PostMapping("/admin/public-graph/relations/{id}:deny")
    @Audited(action = "biz.public-graph:deny", objectType = "relation", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> deny(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                 @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(pub.setRelationState(id, true, body, key));
    }

    @RequirePermission(PublicGraphService.CURATE)
    @PostMapping("/admin/public-graph/relations/{id}:restore")
    @Audited(action = "biz.public-graph:restore", objectType = "relation", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> restore(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                    @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(pub.setRelationState(id, false, body, key));
    }
}
