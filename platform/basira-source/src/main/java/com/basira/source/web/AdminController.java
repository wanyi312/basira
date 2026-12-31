package com.basira.source.web;

import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.collect.AdapterRegistry;
import com.basira.source.collect.FetchRunner;
import com.basira.source.collect.SourceAdmin;
import com.basira.source.collect.SourceRecord;
import com.basira.source.collect.SourceRepository;
import com.basira.source.domain.SourceErrors;
import com.basira.source.upload.UploadPolicy;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 管理台（系统管理员，权限点 source.config:manage，敏感操作记审计）。《信源服务详细设计》第 6 章。 */
@RestController
public class AdminController {

    public record QuotaInput(String orgId, Long dailyBytes, String maxClassification) {
    }

    private final SourceAdmin admin;
    private final SourceRepository repo;
    private final FetchRunner runner;
    private final AdapterRegistry adapters;
    private final UploadPolicy policy;
    private final Clock clock;

    public AdminController(SourceAdmin admin, SourceRepository repo, FetchRunner runner, AdapterRegistry adapters,
                           UploadPolicy policy, Clock clock) {
        this.admin = admin;
        this.repo = repo;
        this.runner = runner;
        this.adapters = adapters;
        this.policy = policy;
        this.clock = clock;
    }

    @RequirePermission("source.config:manage")
    @GetMapping("/admin/sources")
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(repo.all().stream().map(AdminController::full).toList());
    }

    @RequirePermission("source.config:manage")
    @GetMapping("/admin/sources/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(full(admin.get(id)));
    }

    @RequirePermission("source.config:manage")
    @GetMapping("/admin/adapters")
    public ApiResponse<List<Map<String, Object>>> adapters() {
        return ApiResponse.ok(adapters.all().values().stream()
                .map(a -> Map.<String, Object>of("name", a.name(), "type", a.type(), "mode", a.mode().name())).toList());
    }

    @RequirePermission("source.config:manage")
    @PostMapping("/admin/sources")
    @Audited(action = "source.config:create", objectType = "source", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> create(@RequestBody SourceAdmin.SourceInput in) {
        return ApiResponse.ok(full(admin.create(in, ContextHolder.require().actorId())));
    }

    @RequirePermission("source.config:manage")
    @PutMapping("/admin/sources/{id}")
    @Audited(action = "source.config:update", objectType = "source", objectId = "#id")
    public ApiResponse<Map<String, Object>> update(@PathVariable String id, @RequestBody SourceAdmin.SourceInput in) {
        return ApiResponse.ok(full(admin.update(id, in, ContextHolder.require().actorId())));
    }

    @RequirePermission("source.config:manage")
    @PostMapping("/admin/sources/{id}/enable")
    @Audited(action = "source.config:enable", objectType = "source", objectId = "#id")
    public ApiResponse<Map<String, Object>> enable(@PathVariable String id) {
        return ApiResponse.ok(full(admin.setEnabled(id, true, ContextHolder.require().actorId())));
    }

    @RequirePermission("source.config:manage")
    @PostMapping("/admin/sources/{id}/disable")
    @Audited(action = "source.config:disable", objectType = "source", objectId = "#id")
    public ApiResponse<Map<String, Object>> disable(@PathVariable String id) {
        return ApiResponse.ok(full(admin.setEnabled(id, false, ContextHolder.require().actorId())));
    }

    /** 立即探测（同步，不采集数据、不改变状态）。 */
    @RequirePermission("source.config:manage")
    @PostMapping("/admin/sources/{id}/probe")
    public ApiResponse<HealthProbe> probe(@PathVariable String id) {
        return ApiResponse.ok(runner.probe(admin.get(id)));
    }

    /** 立即采集一轮：由持有租约的实例在下一次调度检查时执行。 */
    @RequirePermission("source.config:manage")
    @PostMapping("/admin/sources/{id}/run")
    public ApiResponse<Map<String, Object>> run(@PathVariable String id) {
        SourceRecord s = admin.get(id);
        if (!s.enabled()) {
            throw new BasiraException(SourceErrors.BAD_SOURCE, Msg.of("src.source.disabled"));
        }
        repo.requestRun(id, clock.instant());
        return ApiResponse.ok(Map.of("requested", true));
    }

    @RequirePermission("source.config:manage")
    @GetMapping("/admin/sources/{id}/runs")
    public ApiResponse<List<Map<String, Object>>> runs(@PathVariable String id, @RequestParam(defaultValue = "50") int limit) {
        admin.get(id);
        return ApiResponse.ok(repo.runs(id, limit));
    }

    @RequirePermission("source.config:manage")
    @GetMapping("/admin/collection-areas")
    public ApiResponse<List<Map<String, Object>>> areas() {
        return ApiResponse.ok(admin.areas());
    }

    @RequirePermission("source.config:manage")
    @PostMapping("/admin/collection-areas")
    @Audited(action = "source.area:create", objectType = "collection-area", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> createArea(@RequestBody SourceAdmin.AreaInput in) {
        return ApiResponse.ok(Map.of("id", admin.createArea(in, ContextHolder.require().actorId())));
    }

    @RequirePermission("source.config:manage")
    @PutMapping("/admin/collection-areas/{id}")
    @Audited(action = "source.area:update", objectType = "collection-area", objectId = "#id")
    public ApiResponse<Map<String, Object>> updateArea(@PathVariable String id, @RequestBody SourceAdmin.AreaInput in) {
        admin.updateArea(id, in, ContextHolder.require().actorId());
        return ApiResponse.ok(Map.of("id", id));
    }

    @RequirePermission("source.config:manage")
    @GetMapping("/admin/upload-quotas")
    public ApiResponse<Map<String, Object>> quotas() {
        UploadPolicy.Policy def = policy.defaults();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("classification_levels", policy.levels());
        out.put("default", Map.of("daily_bytes", def.dailyBytes(), "max_classification", def.maxClassification()));
        out.put("orgs", policy.list());
        return ApiResponse.ok(out);
    }

    @RequirePermission("source.config:manage")
    @PutMapping("/admin/upload-quotas")
    @Audited(action = "source.quota:update", objectType = "org", objectId = "#in.orgId()")
    public ApiResponse<Map<String, Object>> putQuota(@RequestBody QuotaInput in) {
        if (in.orgId() == null || in.orgId().isBlank() || in.dailyBytes() == null || in.dailyBytes() < 0
                || in.maxClassification() == null || !policy.levels().contains(in.maxClassification())) {
            throw new BasiraException(SourceErrors.BAD_UPLOAD, Msg.of("src.quota.fields"));
        }
        policy.put(in.orgId(), in.dailyBytes(), in.maxClassification(), ContextHolder.require().actorId(), clock.instant());
        return ApiResponse.ok(Map.of("org_id", in.orgId()));
    }

    static Map<String, Object> full(SourceRecord s) {
        Map<String, Object> m = StatusController.summary(s);
        m.put("adapter", s.adapter());
        m.put("mode", s.mode());
        m.put("config", s.config());
        m.put("credential_ref", s.credentialRef());
        m.put("egress_domains", s.egressDomains());
        m.put("schedule_seconds", s.scheduleSeconds());
        m.put("rate_limit_per_min", s.rateLimitPerMin());
        m.put("daily_call_limit", s.dailyCallLimit());
        m.put("default_reliability", String.valueOf(s.reliability()));
        m.put("enabled", s.enabled());
        m.put("next_run_at", s.nextRunAt());
        m.put("consecutive_failures", s.consecutiveFailures());
        m.put("status_detail", s.statusDetail());
        m.put("version", s.version());
        return m;
    }
}
