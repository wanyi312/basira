package com.basira.model.web;

import com.basira.model.sync.SyncService;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 同步能力（第 8 章）。问答、报告起草见 {@link CopilotController}。 */
@RestController
public class SyncController {

    private final SyncService sync;

    public SyncController(SyncService sync) {
        this.sync = sync;
    }

    @RequirePermission("me.model:invoke")
    @PostMapping("/v1/translate")
    public ApiResponse<Map<String, Object>> translate(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(sync.translate(body));
    }

    @RequirePermission("me.model:invoke")
    @PostMapping("/v1/embed")
    public ApiResponse<Map<String, Object>> embed(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(sync.embed(body));
    }

    /** 事实检测（doc/事实检测设计.md）。 */
    @RequirePermission("me.model:invoke")
    @PostMapping("/v1/fact-check")
    public ApiResponse<Map<String, Object>> factCheck(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(sync.factCheck(body));
    }

    @RequirePermission("me.model:invoke")
    @PostMapping("/v1/summarize")
    public ApiResponse<Map<String, Object>> summarize(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(sync.summarize(body));
    }
}
