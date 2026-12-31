package com.basira.biz.web;

import com.basira.biz.ontology.OntologyService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 本体（8.1）。 */
@RestController
public class OntologyController {

    private final OntologyService ontology;

    public OntologyController(OntologyService ontology) {
        this.ontology = ontology;
    }

    @ServiceOnly
    @GetMapping("/internal/ontology/latest")
    public ApiResponse<Map<String, Object>> latest() {
        return ApiResponse.ok(ontology.export(null));
    }

    @ServiceOnly
    @GetMapping("/internal/ontology/{version}")
    public ApiResponse<Map<String, Object>> version(@PathVariable int version) {
        return ApiResponse.ok(ontology.export(version));
    }

    /** 工作台显示类型名称、图标和筛选用的当前发布版本。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/ontology")
    public ApiResponse<Map<String, Object>> published() {
        return ApiResponse.ok(ontology.export(null));
    }

    @RequirePermission(OntologyService.MANAGE)
    @GetMapping("/admin/ontology")
    public ApiResponse<Map<String, Object>> view() {
        return ApiResponse.ok(ontology.adminView());
    }

    @RequirePermission(OntologyService.MANAGE)
    @PutMapping("/admin/ontology")
    @Audited(action = "biz.ontology:edit", objectType = "ontology", objectId = "#result.data['version']", sensitive = true)
    public ApiResponse<Map<String, Object>> save(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(ontology.saveDraft(body));
    }

    @RequirePermission(OntologyService.MANAGE)
    @PostMapping("/admin/ontology:submit")
    @Audited(action = "biz.ontology:submit", objectType = "ontology", objectId = "#result.data['version']", sensitive = true)
    public ApiResponse<Map<String, Object>> submit() {
        return ApiResponse.ok(ontology.submit());
    }
}
