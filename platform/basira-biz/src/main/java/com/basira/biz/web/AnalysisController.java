package com.basira.biz.web;

import com.basira.biz.assessment.AssessmentService;
import com.basira.biz.assessment.MergeService;
import com.basira.biz.assessment.SplitService;
import com.basira.biz.corroboration.Corroborator;
import com.basira.biz.domain.BizErrors;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 研判结论、关系确认、合并建议、交叉印证（第 3、5 章，2.4）。 */
@RestController
public class AnalysisController {

    private final AssessmentService assessments;
    private final MergeService merges;
    private final Corroborator corroborator;

    private final SplitService splits;

    private com.basira.biz.assessment.DemoteService demotes;

    /** 可信降级（评审 Z31）。 */
    @org.springframework.beans.factory.annotation.Autowired
    public void setDemotes(com.basira.biz.assessment.DemoteService demotes) {
        this.demotes = demotes;
    }

    public AnalysisController(AssessmentService assessments, MergeService merges, SplitService splits, Corroborator corroborator) {
        this.splits = splits;
        this.assessments = assessments;
        this.merges = merges;
        this.corroborator = corroborator;
    }

    @RequirePermission(AssessmentService.EDIT)
    @PostMapping("/assessments")
    @Audited(action = "biz.assessment:create", objectType = "assessment", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body,
                                                   @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(assessments.create(body, key));
    }

    @RequirePermission(AssessmentService.EDIT)
    @PutMapping("/assessments/{id}")
    @Audited(action = "biz.assessment:edit", objectType = "assessment", objectId = "#id")
    public ApiResponse<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                   @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(assessments.update(id, body, key));
    }

    /** 研判结论列表（按标题或编号查找），供选择器使用。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/assessments")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(required = false) String q,
                                                       @RequestParam(required = false) String likelihood,
                                                       @RequestParam(required = false) String confidence) {
        return ApiResponse.ok(assessments.list(q, likelihood, confidence));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/assessments/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(assessments.get(id));
    }

    @RequirePermission(AssessmentService.SUBMIT)
    @PostMapping("/assessments/{id}:submit")
    @Audited(action = "biz.assessment:submit", objectType = "assessment", objectId = "#id")
    public ApiResponse<Map<String, Object>> submit(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assessments.submit(id, body));
    }

    /** 复核依据（评审 Z33）：必须填写理由并选择处理方式，记审计；依据快照更新为当前状态，并记入结论的版本历史。 */
    @RequirePermission(AssessmentService.EDIT)
    @PostMapping("/assessments/{id}:ack-basis")
    @Audited(action = "biz.assessment:ack-basis", objectType = "assessment", objectId = "#id")
    public ApiResponse<Map<String, Object>> ackBasis(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body,
                                                     @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(assessments.acknowledgeBasis(id, body == null ? Map.of() : body, key));
    }

    @RequirePermission(AssessmentService.SUBMIT)
    @PostMapping("/graph/relations/{id}:verify")
    @Audited(action = "biz.relation:verify", objectType = "relation", objectId = "#id")
    public ApiResponse<Map<String, Object>> verifyRelation(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assessments.verifyRelation(id, body));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/merge-suggestions")
    public ApiResponse<List<Map<String, Object>>> suggestions(@RequestParam(required = false) String status) {
        return ApiResponse.ok(merges.list(status));
    }

    /** 人工发起合并（doc/实体手工合并设计.md）。 */
    @RequirePermission(MergeService.SUBMIT)
    @PostMapping("/merge-suggestions")
    @Audited(action = "biz.merge:propose", objectType = "merge_suggestion", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> propose(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(merges.propose(body));
    }

    @RequirePermission(MergeService.SUBMIT)
    @PostMapping("/merge-suggestions/{id}:accept")
    @Audited(action = "biz.merge:accept", objectType = "merge_suggestion", objectId = "#id")
    public ApiResponse<Map<String, Object>> accept(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(merges.accept(id, body));
    }

    @RequirePermission(MergeService.SUBMIT)
    @PostMapping("/merge-suggestions/{id}:reject")
    @Audited(action = "biz.merge:reject", objectType = "merge_suggestion", objectId = "#id")
    public ApiResponse<Map<String, Object>> reject(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(merges.reject(id, body));
    }

    /** 并入该实体、尚未拆分的实体（评审 Z11）。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/graph/entities/{id}/merges")
    public ApiResponse<List<Map<String, Object>>> entityMerges(@PathVariable String id) {
        return ApiResponse.ok(splits.merges(id));
    }

    /** 拆分错误合并：候选实体直接拆分，可信实体走审批（评审 Z11）。 */
    @RequirePermission(MergeService.SUBMIT)
    @PostMapping("/graph/entities/{id}:split")
    @Audited(action = "biz.entity:split", objectType = "entity", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> split(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                  @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        return ApiResponse.ok(splits.split(id, body, key));
    }

    /** 可信对象降级申请：实体、关系降回候选层，结论从“已核实”回到“分析员确认”，必须经审核员审批（评审 Z31）。 */
    @RequirePermission("biz.assessment:submit")
    @PostMapping("/graph/{type}/{id}:demote")
    @Audited(action = "biz.graph:demote", objectType = "graph_object", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> demote(@PathVariable String type, @PathVariable String id,
                                                   @RequestBody Map<String, Object> body) {
        String t = switch (type) {
            case "entities" -> "entity";
            case "relations" -> "relation";
            case "assessments" -> "assessment";
            default -> throw com.basira.biz.support.Json.bad("type");
        };
        return ApiResponse.ok(demotes.request(t, id, body));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/corroborations/{objectType}/{id}")
    public ApiResponse<Map<String, Object>> corroboration(@PathVariable String objectType, @PathVariable String id) {
        Map<String, Object> r = new java.util.LinkedHashMap<>(corroborator.record(objectType, id)
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND)));
        r.put("history", corroborator.history(objectType, id));
        // 当前版本引用的航迹（doc/航迹参与交叉印证设计.md 4.4）
        r.put("tracks", corroborator.tracks((String) r.get("id"), (Integer) r.get("version")));
        return ApiResponse.ok(r);
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/corroboration-rulesets")
    public ApiResponse<Map<String, Object>> rulesets() {
        return ApiResponse.ok(corroborator.rulesets());
    }

    @RequirePermission(Corroborator.EDIT)
    @PutMapping("/corroboration-rulesets/draft")
    @Audited(action = "biz.corroboration-ruleset:edit", objectType = "corroboration_ruleset", objectId = "'draft'")
    public ApiResponse<Map<String, Object>> saveRuleset(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(corroborator.saveDraft(body));
    }

    @RequirePermission(Corroborator.EDIT)
    @PostMapping("/corroboration-rulesets/draft:submit")
    @Audited(action = "biz.corroboration-ruleset:submit", objectType = "corroboration_ruleset", objectId = "'draft'")
    public ApiResponse<Map<String, Object>> submitRuleset() {
        return ApiResponse.ok(corroborator.submit());
    }
}
