package com.basira.biz.web;

import com.basira.biz.factcheck.FactCheckService;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 事实检测（doc/事实检测设计.md）。 */
@RestController
public class FactCheckController {

    private final FactCheckService facts;

    public FactCheckController(FactCheckService facts) {
        this.facts = facts;
    }

    /** 本组织最近一次的结果；没有时 data 为 null。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/assets/{id}/fact-check")
    public ApiResponse<Map<String, Object>> latest(@PathVariable String id) {
        return ApiResponse.ok(facts.latest(id));
    }

    @RequirePermission("biz.workbench:read")
    @PostMapping("/assets/{id}/fact-check")
    public ResponseEntity<?> check(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        Object target = body == null ? null : body.get("target");
        if (target != null && !(target instanceof String t && t.matches("[a-z]{2}(-[A-Za-z]{2})?"))) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.biz.domain.BizErrors.BAD_REQUEST,
                    com.basira.sdk.core.error.Msg.of("biz.field", "target"));
        }
        try {
            return ResponseEntity.ok(ApiResponse.ok(facts.check(id, (String) target)));
        } catch (FactCheckService.Downstream e) {
            return e.response();
        }
    }
}
