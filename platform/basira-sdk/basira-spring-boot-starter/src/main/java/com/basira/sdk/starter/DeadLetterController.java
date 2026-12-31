package com.basira.sdk.starter;

import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.event.DeadLetterReplayer;
import com.basira.sdk.event.DeadLetterStore;
import com.basira.sdk.security.AccessDeniedListener;
import com.basira.sdk.web.ApiResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 死信接口（每个服务相同，经网关为 {@code /api/<服务>/admin/dead-letters}）。权限点为本服务的 {@code <域>.dead-letter:manage}，
 * 预置给系统管理员；重放和丢弃记审计。
 */
@RestController
public class DeadLetterController {

    private final DeadLetterStore store;
    private final DeadLetterReplayer replayer;
    private final String permission;
    private final List<AccessDeniedListener> listeners;
    private final com.basira.sdk.event.OutboxRelay outbox;

    public DeadLetterController(DeadLetterStore store, DeadLetterReplayer replayer, String permission,
                                List<AccessDeniedListener> listeners, com.basira.sdk.event.OutboxRelay outbox) {
        this.outbox = outbox;
        this.store = store;
        this.replayer = replayer;
        this.permission = permission;
        this.listeners = List.copyOf(listeners);
    }

    @GetMapping("/admin/dead-letters")
    public ApiResponse<Map<String, Object>> list(@RequestParam(required = false) String status,
                                                 @RequestParam(defaultValue = "100") int limit) {
        require();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("permission", permission);
        out.put("counts", store.counts());
        out.put("items", store.list(status, limit));
        return ApiResponse.ok(out);
    }

    @GetMapping("/admin/dead-letters/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable long id) {
        require();
        return ApiResponse.ok(store.get(id).orElseThrow(() -> new BasiraException(SdkErrors.NOT_FOUND)));
    }

    /** 交给本服务的处理逻辑重新处理一次。失败时仍为 NEW，返回 SDK-STATE-0003 和错误内容。 */
    @PostMapping("/admin/dead-letters/{id}/replay")
    @Audited(action = "sdk.dead-letter:replay", objectType = "dead_letter", objectId = "#id")
    public ApiResponse<Map<String, Object>> replay(@PathVariable long id) {
        BasiraContext ctx = require();
        DeadLetterStore.ReplayResult r = store.replay(id, ctx.actorId(), replayer).orElseThrow(() -> missingOrHandled(id));
        if (!r.ok()) {
            throw new BasiraException(SdkErrors.DEAD_LETTER_REPLAY_FAILED, Map.of("error", r.error()));
        }
        return ApiResponse.ok(store.get(id).orElseThrow());
    }

    /** 无法修复的死信丢弃，必须写明原因：{@code {"note": "..."}}。 */
    @PostMapping("/admin/dead-letters/{id}/discard")
    @Audited(action = "sdk.dead-letter:discard", objectType = "dead_letter", objectId = "#id")
    public ApiResponse<Map<String, Object>> discard(@PathVariable long id, @RequestBody Map<String, Object> body) {
        BasiraContext ctx = require();
        Object note = body.get("note");
        if (!(note instanceof String s) || s.isBlank()) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "note"));
        }
        if (!store.discard(id, ctx.actorId(), s.strip())) {
            throw missingOrHandled(id);
        }
        return ApiResponse.ok(store.get(id).orElseThrow());
    }

    /** 本服务 outbox 中未发送的事件（评审 Z58）：各状态条数、最早一条的等待时间、FAILED 在前的明细。 */
    @GetMapping("/admin/outbox")
    public ApiResponse<Map<String, Object>> outbox(@RequestParam(defaultValue = "100") int limit) {
        require();
        if (outbox == null) {
            throw new BasiraException(SdkErrors.NOT_FOUND);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stats", outbox.stats());
        out.put("items", outbox.unsent(limit));
        return ApiResponse.ok(out);
    }

    /** 重发 FAILED 的事件：{@code {"id": 123}} 只重发一条，不带 id 时全部重发。 */
    @PostMapping("/admin/outbox:retry")
    @Audited(action = "sdk.outbox:retry", objectType = "outbox")
    public ApiResponse<Map<String, Object>> retryOutbox(@RequestBody(required = false) Map<String, Object> body) {
        require();
        if (outbox == null) {
            throw new BasiraException(SdkErrors.NOT_FOUND);
        }
        Object id = body == null ? null : body.get("id");
        int n = outbox.retryFailed(id instanceof Number num ? num.longValue() : null);
        return ApiResponse.ok(Map.of("requeued", n));
    }

    private BasiraException missingOrHandled(long id) {
        return store.get(id).isPresent() ? new BasiraException(SdkErrors.ILLEGAL_STATE_TRANSITION)
                : new BasiraException(SdkErrors.NOT_FOUND);
    }

    private BasiraContext require() {
        BasiraContext ctx = ContextHolder.require();
        if (!ctx.hasPermission(permission) || ctx.isDelegated()) {
            for (AccessDeniedListener l : listeners) {
                try {
                    l.onDenied(ctx, permission, "missing permission");
                } catch (RuntimeException ignored) {
                    // 审计失败不能改变拒绝结果
                }
            }
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        return ctx;
    }
}
