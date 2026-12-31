package com.basira.model.web;

import com.basira.model.job.JobService;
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

/** 作业（《模型引擎服务详细设计》第 8 章）。 */
@RestController
public class JobController {

    private final JobService jobs;

    public JobController(JobService jobs) {
        this.jobs = jobs;
    }

    @RequirePermission("me.job:submit")
    @PostMapping("/jobs")
    public ApiResponse<Map<String, Object>> submit(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(jobs.submit(body));
    }

    @RequirePermission("me.job:reprocess")
    @PostMapping("/jobs:reprocess")
    @Audited(action = "me.job:reprocess", objectType = "pipeline", objectId = "#body['pipeline_code']")
    public ApiResponse<Map<String, Object>> reprocess(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(jobs.reprocess(body));
    }

    @RequirePermission("me.job:submit")
    @GetMapping("/jobs/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(jobs.get(id));
    }

    @RequirePermission("me.job:submit")
    @GetMapping("/jobs")
    public ApiResponse<List<Map<String, Object>>> byAsset(@RequestParam("asset_id") String assetId) {
        return ApiResponse.ok(jobs.byAsset(assetId));
    }

    @RequirePermission("me.job:submit")
    @PostMapping("/jobs/{id}/resume")
    public ApiResponse<Map<String, Object>> resume(@PathVariable String id,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        Object lang = body == null ? null : body.get("language");
        return ApiResponse.ok(jobs.resume(id, lang == null ? null : String.valueOf(lang)));
    }

    @RequirePermission("me.job:submit")
    @PostMapping("/jobs/{id}/cancel")
    public ApiResponse<Map<String, Object>> cancel(@PathVariable String id) {
        return ApiResponse.ok(jobs.cancel(id));
    }
}
