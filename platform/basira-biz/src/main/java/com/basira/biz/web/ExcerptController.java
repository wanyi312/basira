package com.basira.biz.web;

import com.basira.biz.excerpt.ExcerptService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 证据池（文档情报中心、音频分析台）。 */
@RestController
public class ExcerptController {

    private final ExcerptService excerpts;

    public ExcerptController(ExcerptService excerpts) {
        this.excerpts = excerpts;
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/excerpts")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(name = "asset_id") String assetId) {
        return ApiResponse.ok(excerpts.list(assetId));
    }

    @RequirePermission(ExcerptService.EDIT)
    @PostMapping("/excerpts")
    @Audited(action = "biz.excerpt:create", objectType = "excerpt", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(excerpts.create(body));
    }

    @RequirePermission(ExcerptService.EDIT)
    @DeleteMapping("/excerpts/{id}")
    @Audited(action = "biz.excerpt:delete", objectType = "excerpt", objectId = "#id")
    public ApiResponse<Map<String, Object>> delete(@PathVariable String id) {
        excerpts.delete(id);
        return ApiResponse.ok(Map.of("id", id));
    }
}
