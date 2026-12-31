package com.basira.model.web;

import com.basira.model.domain.ModelErrors;
import com.basira.model.job.JobRunner;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 外部工作节点（Python 等）回调：心跳续租、回传结果。工作节点以服务身份调用，消息头带投递消息中的组织
 * （{@code X-Basira-Org-Id}）。执行令牌失效时返回 {@code continue=false} / {@code accepted=false}，工作节点应放弃该步骤。
 */
@RestController
@ServiceOnly
public class WorkerController {

    private final JobRunner runner;

    public WorkerController(JobRunner runner) {
        this.runner = runner;
    }

    @PostMapping("/internal/worker/jobs/{jobId}/steps/{stepId}/heartbeat")
    @RequirePermission("me.worker:execute")
    public ApiResponse<Map<String, Object>> heartbeat(@PathVariable String jobId, @PathVariable String stepId,
                                                      @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(Map.of("continue", runner.heartbeat(jobId, stepId, token(body),
                body.get("worker_id") == null ? null : String.valueOf(body.get("worker_id")))));
    }

    @PostMapping("/internal/worker/jobs/{jobId}/steps/{stepId}/result")
    @RequirePermission("me.worker:execute")
    public ApiResponse<Map<String, Object>> result(@PathVariable String jobId, @PathVariable String stepId,
                                                   @RequestBody Map<String, Object> body) {
        token(body);
        return ApiResponse.ok(Map.of("accepted", runner.workerResult(jobId, stepId, body)));
    }

    private static String token(Map<String, Object> body) {
        Object t = body.get("run_token");
        if (t == null || t.toString().isBlank()) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", "run_token"));
        }
        return t.toString();
    }
}
