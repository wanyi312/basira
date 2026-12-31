package com.basira.audit.web;

import com.basira.audit.alert.AlertService;
import com.basira.audit.alert.RuleSettings;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 安全告警与告警规则（第 6 章）。 */
@RestController
public class AlertController {

    public static final String HANDLE = "audit.alert:handle";
    public static final String RULES = "audit.alert-rule:manage";

    private final AlertService alerts;
    private final RuleSettings rules;

    public AlertController(AlertService alerts, RuleSettings rules) {
        this.alerts = alerts;
        this.rules = rules;
    }

    @RequirePermission(HANDLE)
    @GetMapping("/security-alerts")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(required = false) String status,
                                                       @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(alerts.list(status, limit));
    }

    @RequirePermission(HANDLE)
    @PostMapping("/security-alerts/{id}/ack")
    @Audited(action = "audit.alert:ack", objectType = "security_alert", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> ack(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(alerts.handle(id, "ACKNOWLEDGED", body));
    }

    @RequirePermission(HANDLE)
    @PostMapping("/security-alerts/{id}/close")
    @Audited(action = "audit.alert:close", objectType = "security_alert", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> close(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(alerts.handle(id, "CLOSED", body));
    }

    @RequirePermission(HANDLE)
    @GetMapping("/security-alert-rules")
    public ApiResponse<List<Map<String, Object>>> rules() {
        return ApiResponse.ok(rules.list());
    }

    @RequirePermission(RULES)
    @PutMapping("/security-alert-rules/{code}")
    @Audited(action = "audit.alert-rule:update", objectType = "alert_rule", objectId = "#code", sensitive = true)
    public ApiResponse<Map<String, Object>> update(@PathVariable String code, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(rules.update(code, body));
    }
}
