package com.basira.source.web;

import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import com.basira.source.upload.UploadService;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 用户上传（经业务服务转发，用户令牌）。 */
@RestController
public class UploadController {

    /** {@code capturedAt}：原始采集时间（ISO-8601，可选，评审 Z37）；不填时记为上传时刻并标“采集时间不详”。 */
    public record StartInput(String fileName, Long sizeBytes, String classification, String description, String language,
                             String capturedAt) {
    }

    private final UploadService uploads;

    public UploadController(UploadService uploads) {
        this.uploads = uploads;
    }

    @RequirePermission("source.asset:upload")
    @PostMapping("/uploads")
    public ApiResponse<Map<String, Object>> start(@RequestBody StartInput in) {
        UploadService.Started s = uploads.start(ContextHolder.require(), in.fileName(),
                in.sizeBytes() == null ? -1 : in.sizeBytes(), in.classification(), in.description(), in.language(), in.capturedAt());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("upload_id", s.uploadId());
        m.put("asset_id", s.assetId());
        m.put("upload_url", s.uploadUrl());
        m.put("expires_at", s.expiresAt());
        return ApiResponse.ok(m);
    }

    @RequirePermission("source.asset:upload")
    @PostMapping("/uploads/{id}/complete")
    public ApiResponse<Map<String, Object>> complete(@PathVariable String id) {
        return ApiResponse.ok(uploads.complete(ContextHolder.require(), id));
    }

    @RequirePermission("source.asset:upload")
    @GetMapping("/uploads/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(uploads.view(ContextHolder.require(), id));
    }
}
