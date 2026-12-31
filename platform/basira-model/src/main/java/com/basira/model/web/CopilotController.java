package com.basira.model.web;

import com.basira.model.copilot.CopilotService;
import com.basira.model.domain.ModelErrors;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 问答、报告起草（SSE，第 5 章）。请求经业务服务转发，带提问人本人的令牌；检索也用这个令牌。
 * 校验、配额、检索失败时返回普通的错误响应；开始生成后以 SSE 事件返回（见 {@link CopilotService#stream}）。
 */
@RestController
public class CopilotController {

    private static final long SSE_TIMEOUT_MS = 120_000;

    private final CopilotService copilot;
    private final ExecutorService executor;
    private final ObjectMapper json;

    public CopilotController(CopilotService copilot, ExecutorService copilotExecutor, ObjectMapper json) {
        this.copilot = copilot;
        this.executor = copilotExecutor;
        this.json = json;
    }

    @RequirePermission("me.copilot:use")
    @PostMapping("/v1/copilot")
    public SseEmitter ask(@RequestHeader("Authorization") String authorization, @RequestBody Map<String, Object> body) {
        return start(copilot.prepareCopilot(authorization, body));
    }

    @RequirePermission("me.copilot:use")
    @PostMapping("/v1/draft")
    public SseEmitter draft(@RequestHeader("Authorization") String authorization, @RequestBody Map<String, Object> body) {
        return start(copilot.prepareDraft(authorization, body));
    }

    /** AI 研判摘要（doc/融合研判工作台与AI研判摘要设计.md 2.1），由业务服务转发。 */
    @RequirePermission("me.brief:use")
    @PostMapping("/v1/brief")
    public SseEmitter brief(@RequestHeader("Authorization") String authorization, @RequestBody Map<String, Object> body) {
        return start(copilot.prepareBrief(authorization, body));
    }

    @RequirePermission("me.copilot:use")
    @GetMapping("/v1/copilot/sessions")
    public ApiResponse<List<Map<String, Object>>> sessions() {
        return ApiResponse.ok(copilot.mySessions());
    }

    @RequirePermission("me.copilot:use")
    @GetMapping("/v1/copilot/sessions/{id}")
    public ApiResponse<List<Map<String, Object>>> session(@PathVariable String id) {
        return ApiResponse.ok(copilot.session(id));
    }

    private SseEmitter start(CopilotService.Prepared p) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        boolean[] closed = {false};
        emitter.onCompletion(() -> closed[0] = true);
        emitter.onTimeout(() -> closed[0] = true);
        emitter.onError(e -> closed[0] = true);
        CopilotService.Sink sink = (name, data) -> {
            if (closed[0]) {
                return;                         // 浏览器已断开：继续生成以便保存记录，但不再发送
            }
            try {
                emitter.send(SseEmitter.event().name(name).data(json.writeValueAsString(data), MediaType.APPLICATION_JSON));
            } catch (IOException | IllegalStateException e) {
                closed[0] = true;
            }
        };
        try {
            executor.execute(() -> ContextHolder.runWith(p.ctx(), () -> {
                try {
                    copilot.stream(p, sink);
                } catch (RuntimeException e) {
                    sink.event("error", Map.of("code", ModelErrors.DEPENDENCY.code(), "turn_id", p.turnId()));
                } finally {
                    if (!closed[0]) {
                        emitter.complete();
                    }
                }
            }));
        } catch (RejectedExecutionException e) {
            throw new BasiraException(ModelErrors.NO_PROVIDER);
        }
        return emitter;
    }
}
