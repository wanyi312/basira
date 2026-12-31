package com.basira.data.web;

import com.basira.data.kb.KnowledgeService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 知识库：资料维护（本组织）、检索（本组织 + 公共知识）。 */
@RestController
public class KnowledgeController {

    private final KnowledgeService kb;

    public KnowledgeController(KnowledgeService kb) {
        this.kb = kb;
    }

    @PostMapping("/kb/documents")
    @RequirePermission("data.kb:manage")
    @Audited(action = "data.kb:create", objectType = "kb_document", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kb.create(body));
    }

    @GetMapping("/kb/documents")
    @RequirePermission("data.content:read")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(required = false) String q,
                                                       @RequestParam(required = false) String status,
                                                       @RequestParam(defaultValue = "50") int limit,
                                                       @RequestParam(defaultValue = "0") int offset) {
        return ApiResponse.ok(kb.list(q == null || q.isBlank() ? null : q.strip(), status, limit, offset));
    }

    @GetMapping("/kb/documents/{id}")
    @RequirePermission("data.content:read")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(kb.detail(id));
    }

    @PostMapping("/kb/documents/{id}/disable")
    @RequirePermission("data.kb:manage")
    @Audited(action = "data.kb:disable", objectType = "kb_document", objectId = "#id")
    public ApiResponse<Map<String, Object>> disable(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        String reason = b.get("reason") == null ? null : String.valueOf(b.get("reason")).strip();
        return ApiResponse.ok(kb.setStatus(id, false, reason == null || reason.isEmpty() ? null
                : reason.length() > 200 ? reason.substring(0, 200) : reason, version(b)));
    }

    @PostMapping("/kb/documents/{id}/enable")
    @RequirePermission("data.kb:manage")
    @Audited(action = "data.kb:enable", objectType = "kb_document", objectId = "#id")
    public ApiResponse<Map<String, Object>> enable(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(kb.setStatus(id, true, null, version(body == null ? Map.of() : body)));
    }

    @PostMapping("/kb/search")
    @RequirePermission("data.content:read")
    public ApiResponse<Map<String, Object>> search(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(kb.search(body));
    }

    private static Integer version(Map<String, Object> b) {
        return b.get("expected_version") instanceof Number n ? n.intValue() : null;
    }
}
