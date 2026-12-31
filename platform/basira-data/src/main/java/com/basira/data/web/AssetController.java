package com.basira.data.web;

import com.basira.data.asset.AssetService;
import com.basira.data.machine.MachineService;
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

/** 原始层与机器层（《数据知识服务详细设计》5.2）。 */
@RestController
public class AssetController {

    private final AssetService assets;
    private final MachineService machine;

    public AssetController(AssetService assets, MachineService machine) {
        this.assets = assets;
        this.machine = machine;
    }

    @RequirePermission("data.raw:write")
    @PostMapping("/assets")
    public ApiResponse<Map<String, Object>> register(@RequestBody Map<String, Object> body,
                                                     @RequestParam(name = "url_scope", required = false) String urlScope) {
        return ApiResponse.ok(assets.register(body, urlScope));
    }

    @RequirePermission("data.raw:write")
    @PostMapping("/assets/{id}/complete")
    public ApiResponse<Map<String, Object>> complete(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(assets.complete(id, body == null ? Map.of() : body));
    }

    @RequirePermission("data.raw:write")
    @PostMapping("/assets/{id}/reject")
    public ApiResponse<Map<String, Object>> reject(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assets.reject(id, body.get("reason") == null ? null : body.get("reason").toString()));
    }

    /** 归档、恢复：业务服务检查用户权限后代为写入（{@code actor_id} 为操作人）。 */
    @RequirePermission("data.asset:archive")
    @PostMapping("/assets/{id}/archive")
    public ApiResponse<Map<String, Object>> archive(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assets.archive(id, body));
    }

    @RequirePermission("data.asset:archive")
    @PostMapping("/assets/{id}/restore")
    public ApiResponse<Map<String, Object>> restore(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assets.restore(id, body));
    }

    /** 纠正密级、语种（评审 Z04、Z17）：业务服务检查用户权限、降密审批后代为写入。 */
    @RequirePermission("data.asset:correct")
    @PostMapping("/assets/{id}/correct")
    public ApiResponse<Map<String, Object>> correct(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assets.correct(id, body));
    }

    /** 获取记录与纠正记录。 */
    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/acquisitions")
    public ApiResponse<Map<String, Object>> acquisitions(@PathVariable String id) {
        return ApiResponse.ok(assets.provenance(id));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets")
    public ApiResponse<Map<String, Object>> list(@RequestParam(name = "source_type") String sourceType,
                                                 @RequestParam(name = "source_id", required = false) java.util.List<String> sourceIds,
                                                 @RequestParam(required = false) java.util.List<String> ids,
                                                 @RequestParam(required = false) String q,
                                                 @RequestParam(required = false) String language,
                                                 @RequestParam(required = false) java.util.List<String> status,
                                                 @RequestParam(required = false) String classification,
                                                 @RequestParam(required = false) String before,
                                                 @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(assets.list(sourceType, sourceIds, ids, q, language, status, classification, before, limit));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        Map<String, Object> a = new java.util.LinkedHashMap<>(assets.get(id));
        // 音频的人工修订转写版本（没有为 0）：模型引擎据此选择按修订处理的流水线，工作台据此显示和提交修改
        if ("audio".equals(a.get("source_type"))) {
            a.put("transcript_version", machine.transcriptVersion(id));
        }
        return ApiResponse.ok(a);
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/transcript")
    public ApiResponse<Map<String, Object>> transcript(@PathVariable String id) {
        return ApiResponse.ok(machine.transcript(id));
    }

    /** 人工修订音频转写：业务服务检查用户权限后代为写入（{@code actor_id} 为操作人）。 */
    @RequirePermission("data.transcript:write")
    @PostMapping("/assets/{id}/transcript")
    public ApiResponse<Map<String, Object>> editTranscript(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(machine.editTranscript(id, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/download-url")
    public ApiResponse<Map<String, Object>> downloadUrl(@PathVariable String id,
                                                        @RequestParam(name = "url_scope", required = false) String urlScope) {
        return ApiResponse.ok(assets.downloadUrl(id, urlScope));
    }

    @RequirePermission("data.machine:write")
    @PutMapping("/assets/{id}/machine-results/{taskId}")
    public ApiResponse<Map<String, Object>> machineResults(@PathVariable String id, @PathVariable String taskId,
                                                           @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(machine.store(id, taskId, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/segments")
    public ApiResponse<List<Map<String, Object>>> segments(@PathVariable String id,
                                                           @RequestParam(defaultValue = "false") boolean all) {
        return ApiResponse.ok(machine.segments(id, all));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/speakers")
    public ApiResponse<List<Map<String, Object>>> speakers(@PathVariable String id,
                                                           @RequestParam(defaultValue = "false") boolean all) {
        return ApiResponse.ok(machine.speakers(id, all));
    }

    /** 说话人身份确认：业务服务检查用户权限后代为写入（{@code actor_id} 为操作人）。 */
    @RequirePermission("data.graph:write")
    @PutMapping("/assets/{id}/speakers/{label}/identity")
    public ApiResponse<Map<String, Object>> confirmSpeaker(@PathVariable String id, @PathVariable String label,
                                                           @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(machine.confirmSpeaker(id, label, body));
    }

    @RequirePermission("data.graph:write")
    @PostMapping("/assets/{id}/speakers/{label}/identity:revoke")
    public ApiResponse<Map<String, Object>> revokeSpeaker(@PathVariable String id, @PathVariable String label,
                                                          @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(machine.revokeSpeaker(id, label, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/mentions")
    public ApiResponse<List<Map<String, Object>>> mentions(@PathVariable String id,
                                                           @RequestParam(defaultValue = "false") boolean all) {
        return ApiResponse.ok(machine.mentions(id, all));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/assertions")
    public ApiResponse<List<Map<String, Object>>> assertions(@PathVariable String id,
                                                             @RequestParam(defaultValue = "false") boolean all) {
        return ApiResponse.ok(machine.assertions(id, all));
    }
}
