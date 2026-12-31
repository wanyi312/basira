package com.basira.data.web;

import com.basira.data.graph.FusionQueries;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 融合研判工作台的批量查询（doc/融合研判工作台与AI研判摘要设计.md 4.2）。 */
@RestController
public class FusionController {

    private final FusionQueries fusion;

    public FusionController(FusionQueries fusion) {
        this.fusion = fusion;
    }

    @RequirePermission("data.content:read")
    @PostMapping("/graph/evidence:query")
    public ApiResponse<Map<String, Object>> evidence(@RequestBody Map<String, Object> body) {
        int per = 3;
        if (body.get("per_object") != null) {
            if (!(body.get("per_object") instanceof Number n)) {
                throw com.basira.data.graph.Correlations.bad("per_object");
            }
            per = n.intValue();
        }
        return ApiResponse.ok(fusion.evidence(ids(body.get("relation_ids"), "relation_ids"), ids(body.get("entity_ids"), "entity_ids"), per));
    }

    @RequirePermission("data.content:read")
    @GetMapping(value = "/assessments", params = "basis_any")
    public ApiResponse<List<Map<String, Object>>> byBasis(@RequestParam("basis_any") List<String> refs,
                                                          @RequestParam(required = false) List<String> states) {
        return ApiResponse.ok(fusion.assessmentsByBasis(refs, states));
    }

    @RequirePermission("data.content:read")
    @PostMapping("/assets/graph-objects")
    public ApiResponse<Map<String, Object>> graphObjects(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(fusion.graphObjects(ids(body.get("asset_ids"), "asset_ids")));
    }

    private static List<String> ids(Object v, String field) {
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> l) || !l.stream().allMatch(x -> x instanceof String s && s.matches("[A-Za-z0-9_-]{1,40}"))) {
            throw com.basira.data.graph.Correlations.bad(field);
        }
        return l.stream().map(String.class::cast).distinct().toList();
    }
}
