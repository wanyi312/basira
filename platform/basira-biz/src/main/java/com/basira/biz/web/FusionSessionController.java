package com.basira.biz.web;

import com.basira.biz.factcheck.FactCheckService;
import com.basira.biz.fusionsession.FusionSessionService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/** 融合研判工作台（doc/融合研判工作台与AI研判摘要设计.md 4.1）。下游（数据服务）的错误原样返回。 */
@RestController
public class FusionSessionController {

    private final FusionSessionService sessions;

    public FusionSessionController(FusionSessionService sessions) {
        this.sessions = sessions;
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/fusion/sessions")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(defaultValue = "false") boolean mine,
                                                       @RequestParam(required = false) String q,
                                                       @RequestParam(required = false) String status) {
        return ApiResponse.ok(sessions.list(mine, q, status));
    }

    @RequirePermission(FusionSessionService.EDIT)
    @PostMapping("/fusion/sessions")
    @Audited(action = "biz.fusion-session:create", objectType = "fusion_session", objectId = "#result.body.data['id']")
    public ResponseEntity<?> create(@RequestBody Map<String, Object> body) {
        return downstream(() -> sessions.create(body));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/fusion/sessions/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(sessions.get(id));
    }

    @RequirePermission(FusionSessionService.EDIT)
    @PutMapping("/fusion/sessions/{id}")
    @Audited(action = "biz.fusion-session:edit", objectType = "fusion_session", objectId = "#id")
    public ApiResponse<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(sessions.update(id, body));
    }

    @RequirePermission(FusionSessionService.EDIT)
    @PostMapping("/fusion/sessions/{id}:archive")
    @Audited(action = "biz.fusion-session:archive", objectType = "fusion_session", objectId = "#id")
    public ApiResponse<Map<String, Object>> archive(@PathVariable String id) {
        return ApiResponse.ok(sessions.archive(id, true));
    }

    @RequirePermission(FusionSessionService.EDIT)
    @PostMapping("/fusion/sessions/{id}:restore")
    @Audited(action = "biz.fusion-session:restore", objectType = "fusion_session", objectId = "#id")
    public ApiResponse<Map<String, Object>> restore(@PathVariable String id) {
        return ApiResponse.ok(sessions.archive(id, false));
    }

    /** 范围聚合（只读）：子图、证据摘要、印证、钉选对象的变化。 */
    @RequirePermission("biz.workbench:read")
    @PostMapping("/fusion/sessions/{id}/scope")
    public ResponseEntity<?> scope(@PathVariable String id) {
        return downstream(() -> sessions.scope(id));
    }

    /** 生成 AI 研判或追问（SSE）。模型引擎另行检查 {@code me.brief:use} 和配额。 */
    @RequirePermission("biz.workbench:read")
    @PostMapping("/fusion/sessions/{id}/brief")
    @Audited(action = "biz.fusion-session:brief", objectType = "fusion_session", objectId = "#id")
    public ResponseEntity<StreamingResponseBody> brief(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        try {
            return sessions.brief(id, body == null ? Map.of() : body);
        } catch (FactCheckService.Downstream e) {
            byte[] bytes = e.response().getBody() == null ? new byte[0] : e.response().getBody();
            return ResponseEntity.status(e.response().getStatusCode()).contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .body(out -> out.write(bytes));
        }
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/fusion/sessions/{id}/briefs")
    public ApiResponse<List<Map<String, Object>>> briefs(@PathVariable String id) {
        return ApiResponse.ok(sessions.briefs(id));
    }

    /** 疑似重复的结论：{@code basis}（type:id，可多个），默认是钉选的对象。 */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/fusion/sessions/{id}/similar-assessments")
    public ResponseEntity<?> similar(@PathVariable String id, @RequestParam(required = false) List<String> basis) {
        return downstream(() -> sessions.similar(id, basis));
    }

    private static ResponseEntity<?> downstream(Supplier<Object> action) {
        try {
            return ResponseEntity.ok(ApiResponse.ok(action.get()));
        } catch (FactCheckService.Downstream e) {
            return e.response();
        }
    }
}
