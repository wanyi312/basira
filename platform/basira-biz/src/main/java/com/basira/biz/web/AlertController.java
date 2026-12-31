package com.basira.biz.web;

import com.basira.biz.alert.AlertRuleService;
import com.basira.biz.alert.AlertService;
import com.basira.biz.watch.WatchlistService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 告警、告警规则、关注范围（第 4 章、2.2）。 */
@RestController
public class AlertController {

    private final AlertService alerts;
    private final AlertRuleService rules;
    private final WatchlistService watchlists;
    private final com.basira.biz.rule.RuleDryRun dryRun;
    private final com.basira.biz.rule.RiskScorer risk;

    public AlertController(AlertService alerts, AlertRuleService rules, WatchlistService watchlists,
                           com.basira.biz.rule.RuleDryRun dryRun, com.basira.biz.rule.RiskScorer risk) {
        this.dryRun = dryRun;
        this.risk = risk;
        this.alerts = alerts;
        this.rules = rules;
        this.watchlists = watchlists;
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/alerts")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(required = false) String status,
                                                       @RequestParam(required = false) String severity,
                                                       @RequestParam(name = "asset_id", required = false) String assetId,
                                                       @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(alerts.list(status, severity, assetId, limit));
    }

    // ---------------------------------------------------------------- 风险分（doc/风险分制设计.md）

    /** 一批素材的风险分和构成（最多 200 个）；没有分数的不返回。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/risk")
    public ApiResponse<List<Map<String, Object>>> risk(@RequestParam(name = "asset_ids") String assetIds) {
        List<String> ids = java.util.Arrays.stream(assetIds.split(",")).map(String::strip).filter(s -> !s.isEmpty()).distinct().toList();
        if (ids.size() > 200) {
            throw com.basira.biz.support.Json.bad("asset_ids");
        }
        return ApiResponse.ok(risk.forAssets(ids));
    }

    /** 风险队列：时间范围内有分数的素材，按分数从高到低；level 表示“该级别及以上”。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/risk/assets")
    public ApiResponse<List<Map<String, Object>>> riskAssets(@RequestParam(name = "source_type", required = false) String sourceType,
                                                             @RequestParam(required = false) String level,
                                                             @RequestParam(defaultValue = "24") int hours,
                                                             @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(risk.list(sourceType, level, Math.max(1, Math.min(24 * 30, hours)), Math.max(1, Math.min(200, limit))));
    }

    /** 风险总览：各级别数量、命中最多的规则、关注实体数。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/risk/summary")
    public ApiResponse<Map<String, Object>> riskSummary(@RequestParam(name = "source_type", required = false) String sourceType,
                                                        @RequestParam(defaultValue = "24") int hours) {
        return ApiResponse.ok(risk.summary(sourceType, Math.max(1, Math.min(24 * 30, hours))));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/alerts/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(alerts.get(id));
    }

    /** 处置：acknowledge、investigate、confirm、false_positive、escalate、close、reopen（必须填写原因）。 */
    @RequirePermission(AlertService.HANDLE)
    @PostMapping({"/alerts/{id}:acknowledge", "/alerts/{id}:investigate", "/alerts/{id}:confirm", "/alerts/{id}:false_positive",
            "/alerts/{id}:escalate", "/alerts/{id}:close", "/alerts/{id}:reopen"})
    @Audited(action = "biz.alert:handle", objectType = "alert", objectId = "#id")
    public ApiResponse<Map<String, Object>> transition(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                       jakarta.servlet.http.HttpServletRequest req) {
        String uri = req.getRequestURI();
        String action = uri.substring(uri.lastIndexOf(':') + 1);
        return ApiResponse.ok(alerts.transition(id, action, body));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/alert-rules")
    public ApiResponse<List<Map<String, Object>>> rules() {
        return ApiResponse.ok(rules.list());
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/alert-rules/{id}")
    public ApiResponse<Map<String, Object>> rule(@PathVariable String id) {
        return ApiResponse.ok(rules.get(id));
    }

    /** 试运行（4.2）：用最近 1–7 天记录的事实计算候选规则会产生多少告警，不写入告警。 */
    @RequirePermission("biz.alert-rule:edit")
    @PostMapping("/alert-rules:dry-run")
    public ApiResponse<Map<String, Object>> dryRun(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(dryRun.run(body));
    }

    @RequirePermission(AlertRuleService.EDIT)
    @PostMapping("/alert-rules")
    @Audited(action = "biz.alert-rule:create", objectType = "alert_rule", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(rules.create(body));
    }

    @RequirePermission(AlertRuleService.EDIT)
    @PutMapping("/alert-rules/{id}")
    @Audited(action = "biz.alert-rule:edit", objectType = "alert_rule", objectId = "#id")
    public ApiResponse<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(rules.update(id, body));
    }

    @RequirePermission(AlertRuleService.SUBMIT)
    @PostMapping("/alert-rules/{id}:submit")
    @Audited(action = "biz.alert-rule:submit", objectType = "alert_rule", objectId = "#id")
    public ApiResponse<Map<String, Object>> submit(@PathVariable String id) {
        return ApiResponse.ok(rules.submit(id));
    }

    @RequirePermission(AlertRuleService.EDIT)
    @PostMapping("/alert-rules/{id}:disable")
    @Audited(action = "biz.alert-rule:disable", objectType = "alert_rule", objectId = "#id")
    public ApiResponse<Map<String, Object>> disable(@PathVariable String id) {
        return ApiResponse.ok(rules.setEnabled(id, false));
    }

    @RequirePermission(AlertRuleService.EDIT)
    @PostMapping("/alert-rules/{id}:enable")
    @Audited(action = "biz.alert-rule:enable", objectType = "alert_rule", objectId = "#id")
    public ApiResponse<Map<String, Object>> enable(@PathVariable String id) {
        return ApiResponse.ok(rules.setEnabled(id, true));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/watchlists")
    public ApiResponse<List<Map<String, Object>>> watchlists() {
        return ApiResponse.ok(watchlists.list());
    }

    @RequirePermission(WatchlistService.EDIT)
    @PostMapping("/watchlists")
    @Audited(action = "biz.watchlist:create", objectType = "watchlist", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> createWatchlist(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(watchlists.create(body));
    }

    @RequirePermission(WatchlistService.EDIT)
    @PutMapping("/watchlists/{id}")
    @Audited(action = "biz.watchlist:edit", objectType = "watchlist", objectId = "#id")
    public ApiResponse<Map<String, Object>> updateWatchlist(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(watchlists.update(id, body));
    }
}
