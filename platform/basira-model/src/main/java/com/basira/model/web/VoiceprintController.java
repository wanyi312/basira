package com.basira.model.web;

import com.basira.model.voiceprint.VoiceprintService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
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

/** 声纹库（第 6 章）：工作台经网关直接调用（用户令牌）；换引擎后的重新提取由系统管理员发起。 */
@RestController
public class VoiceprintController {

    private final VoiceprintService voiceprints;

    public VoiceprintController(VoiceprintService voiceprints) {
        this.voiceprints = voiceprints;
    }

    @RequirePermission("me.voiceprint:read")
    @GetMapping("/voiceprints")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(name = "entity_id", required = false) String entityId,
                                                       @RequestParam(name = "include_revoked", defaultValue = "false") boolean revoked) {
        return ApiResponse.ok(voiceprints.list(ctx(), entityId, revoked));
    }

    @RequirePermission("me.voiceprint:read")
    @GetMapping("/voiceprints/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(voiceprints.get(ctx(), id));
    }

    @RequirePermission("me.voiceprint:enroll")
    @Audited(action = "me.voiceprint:enroll", objectType = "voiceprint", objectId = "#result.data['id']")
    @PostMapping("/voiceprints")
    public ApiResponse<Map<String, Object>> enroll(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(voiceprints.enroll(ctx(), body));
    }

    @RequirePermission("me.voiceprint:enroll")
    @Audited(action = "me.voiceprint:revoke", objectType = "voiceprint", objectId = "#id")
    @PostMapping("/voiceprints/{id}:revoke")
    public ApiResponse<Map<String, Object>> revoke(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(voiceprints.revoke(ctx(), id, body));
    }

    @RequirePermission("me.config:manage")
    @Audited(action = "me.voiceprint:reextract", objectType = "voiceprint", objectId = "'*'")
    @PostMapping("/admin/voiceprints:reextract")
    public ApiResponse<Map<String, Object>> reextract(@RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(voiceprints.reextract(Math.max(1, Math.min(1000, limit))));
    }

    private static BasiraContext ctx() {
        return ContextHolder.current().orElseThrow();
    }
}
