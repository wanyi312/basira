package com.basira.biz.web;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ProcessDefs;
import com.basira.biz.support.Json;
import com.basira.biz.support.OrgScope;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 审批（第 7 章）：待办、已办、我发起的、审批操作；流程定义（组织管理员）、流程模板（系统管理员）；待办对账（内部）。 */
@RestController
public class ApprovalController {

    private final ApprovalEngine engine;
    private final ProcessDefs defs;
    private final OrgScope orgScope;

    public ApprovalController(ApprovalEngine engine, ProcessDefs defs, OrgScope orgScope) {
        this.engine = engine;
        this.defs = defs;
        this.orgScope = orgScope;
    }

    @RequirePermission(ApprovalEngine.ACT)
    @GetMapping("/approvals/todo")
    public ApiResponse<List<Map<String, Object>>> todo() {
        return ApiResponse.ok(engine.todo());
    }

    @RequirePermission(ApprovalEngine.ACT)
    @GetMapping("/approvals/done")
    public ApiResponse<List<Map<String, Object>>> done() {
        return ApiResponse.ok(engine.done());
    }

    /** 我发起的（任何能提交业务的人都可以查看自己的申请）。 */
    @GetMapping("/approvals/mine")
    public ApiResponse<List<Map<String, Object>>> mine() {
        return ApiResponse.ok(engine.mine());
    }

    @GetMapping("/approvals/{id}")
    public ApiResponse<Map<String, Object>> detail(@PathVariable String id) {
        return ApiResponse.ok(engine.detail(id));
    }

    /** 审批对象的内容（审批即知悉）：读取留审计。 */
    @GetMapping("/approvals/{id}/subject")
    @Audited(action = "biz.approval:view-subject", objectType = "approval", objectId = "#id")
    public ApiResponse<Map<String, Object>> subject(@PathVariable String id) {
        return ApiResponse.ok(engine.subject(id));
    }

    @RequirePermission(ApprovalEngine.ACT)
    @PostMapping("/approvals/tasks/{id}:approve")
    @Audited(action = "biz.approval:approve", objectType = "approval_task", objectId = "#id")
    public ApiResponse<Map<String, Object>> approve(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        @SuppressWarnings("unchecked")
        Map<String, Object> decision = b.get("decision") instanceof Map<?, ?> d ? (Map<String, Object>) d : null;
        return ApiResponse.ok(engine.act(id, true, Json.text(b, "comment", 2000, false), decision));
    }

    @RequirePermission(ApprovalEngine.ACT)
    @PostMapping("/approvals/tasks/{id}:reject")
    @Audited(action = "biz.approval:reject", objectType = "approval_task", objectId = "#id")
    public ApiResponse<Map<String, Object>> reject(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(engine.act(id, false, Json.text(body, "comment", 2000, true)));
    }

    @PostMapping("/approvals/tasks/{id}:transfer")
    @Audited(action = "biz.approval:transfer", objectType = "approval_task", objectId = "#id")
    public ApiResponse<Map<String, Object>> transfer(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(engine.transfer(id, Json.text(body, "to_account_id", 48, true), Json.text(body, "comment", 2000, false)));
    }

    @PostMapping("/approvals/{id}:withdraw")
    @Audited(action = "biz.approval:withdraw", objectType = "approval", objectId = "#id")
    public ApiResponse<Map<String, Object>> withdraw(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(engine.withdraw(id, Json.text(body == null ? Map.of() : body, "comment", 2000, false)));
    }

    @RequirePermission(ApprovalEngine.MANAGE)
    @GetMapping("/admin/processes")
    public ApiResponse<List<Map<String, Object>>> processes() {
        return ApiResponse.ok(defs.orgView());
    }

    @RequirePermission(ApprovalEngine.MANAGE)
    @PutMapping("/admin/processes/{bizType}")
    @Audited(action = "biz.process:manage", objectType = "process", objectId = "#bizType", sensitive = true)
    public ApiResponse<Map<String, Object>> putProcess(@PathVariable String bizType, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(defs.putOrg(bizType, body));
    }

    @RequirePermission("biz.process-template:manage")
    @GetMapping("/admin/process-templates")
    public ApiResponse<List<Map<String, Object>>> templates() {
        return ApiResponse.ok(defs.templates());
    }

    @RequirePermission("biz.process-template:manage")
    @PutMapping("/admin/process-templates/{bizType}")
    @Audited(action = "biz.process-template:manage", objectType = "process_template", objectId = "#bizType", sensitive = true)
    public ApiResponse<Map<String, Object>> putTemplate(@PathVariable String bizType, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(defs.putTemplate(bizType, body));
    }

    /** 通知交付服务的待办对账（第 11 章）。 */
    @ServiceOnly("svc:basira-ntf")
    @GetMapping("/internal/approvals/open-tasks")
    public ApiResponse<List<Map<String, Object>>> openTasks(@RequestParam("org_id") String orgId) {
        return ApiResponse.ok(orgScope.call(orgId, engine::openTasks));
    }
}
