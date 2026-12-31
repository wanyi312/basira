package com.basira.biz.web;

import com.basira.biz.rule.RuleFailures;
import com.basira.biz.rule.RuleRunner;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.web.ApiResponse;
import com.basira.sdk.security.RequirePermission;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 规则执行失败（评审 Z58）：列表、重试、忽略。由维护告警规则的人处理。 */
@RestController
public class RuleFailureController {

    private final RuleFailures failures;
    private final RuleRunner runner;

    public RuleFailureController(RuleFailures failures, RuleRunner runner) {
        this.failures = failures;
        this.runner = runner;
    }

    @RequirePermission("biz.alert-rule:edit")
    @GetMapping("/alert-rules/failures")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(required = false) String status) {
        return ApiResponse.ok(failures.list(status));
    }

    @RequirePermission("biz.alert-rule:edit")
    @PostMapping("/alert-rules/failures/{id}:retry")
    @Audited(action = "biz.rule-failure:retry", objectType = "rule_failure", objectId = "#id")
    public ApiResponse<Map<String, Object>> retry(@PathVariable String id) {
        return ApiResponse.ok(runner.retry(id));
    }

    @RequirePermission("biz.alert-rule:edit")
    @PostMapping("/alert-rules/failures/{id}:ignore")
    @Audited(action = "biz.rule-failure:ignore", objectType = "rule_failure", objectId = "#id")
    public ApiResponse<Map<String, Object>> ignore(@PathVariable String id) {
        failures.claim(id); // 不存在或已处理时报错
        failures.resolve(id, "IGNORED");
        return ApiResponse.ok(Map.of("id", id, "status", "IGNORED"));
    }
}
