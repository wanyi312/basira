package com.basira.model.web;

import com.basira.model.eval.EvaluationService;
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

/** 模型评测（平台系统管理员）：评测集、执行评测、设定基线。 */
@RestController
public class EvaluationController {

    private final EvaluationService evals;

    public EvaluationController(EvaluationService evals) {
        this.evals = evals;
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/evaluations/sets")
    public ApiResponse<List<Map<String, Object>>> sets() {
        return ApiResponse.ok(evals.sets());
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/evaluations/sets")
    @Audited(action = "me.eval-set:create", objectType = "eval_set", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> createSet(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(evals.createSet(body));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/evaluations/sets/{id}")
    public ApiResponse<Map<String, Object>> set(@PathVariable String id) {
        return ApiResponse.ok(evals.getSet(id, true));
    }

    @RequirePermission("me.config:manage")
    @DeleteMapping("/admin/evaluations/sets/{id}")
    @Audited(action = "me.eval-set:delete", objectType = "eval_set", objectId = "#id")
    public ApiResponse<Map<String, Object>> deleteSet(@PathVariable String id) {
        evals.deleteSet(id);
        return ApiResponse.ok(Map.of("id", id));
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/evaluations/sets/{id}/runs")
    @Audited(action = "me.eval:run", objectType = "eval_set", objectId = "#id")
    public ApiResponse<Map<String, Object>> start(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(evals.start(id, String.valueOf(body.get("provider_id"))));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/evaluations/runs")
    public ApiResponse<List<Map<String, Object>>> runs(@RequestParam(name = "set_id", required = false) String setId) {
        return ApiResponse.ok(evals.runs(setId));
    }

    @RequirePermission("me.config:manage")
    @GetMapping("/admin/evaluations/runs/{id}")
    public ApiResponse<Map<String, Object>> run(@PathVariable String id) {
        return ApiResponse.ok(evals.run(id, true));
    }

    @RequirePermission("me.config:manage")
    @PostMapping("/admin/evaluations/runs/{id}/baseline")
    @Audited(action = "me.eval:baseline", objectType = "eval_run", objectId = "#id")
    public ApiResponse<Map<String, Object>> baseline(@PathVariable String id) {
        return ApiResponse.ok(evals.setBaseline(id));
    }
}
