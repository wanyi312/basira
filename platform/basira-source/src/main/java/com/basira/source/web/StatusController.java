package com.basira.source.web;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.web.ApiResponse;
import com.basira.source.collect.SourceRecord;
import com.basira.source.collect.SourceRepository;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工作台的信源健康概览：只有状态，不含配置。工作台据此如实显示“某信源已离线，数据截至某时间”。
 * 组织成员（工作台权限或上传权限）和系统管理员都可以查看。
 */
@RestController
public class StatusController {

    static final String[] READERS = {"biz.workbench:read", "source.asset:upload", "source.config:manage"};

    private final SourceRepository repo;

    public StatusController(SourceRepository repo) {
        this.repo = repo;
    }

    @GetMapping("/sources/status")
    public ApiResponse<List<Map<String, Object>>> status() {
        var ctx = ContextHolder.require();
        if (Arrays.stream(READERS).noneMatch(ctx::hasPermission)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED, Map.of("required", String.join("|", READERS)));
        }
        return ApiResponse.ok(repo.all().stream().map(StatusController::summary).toList());
    }

    static Map<String, Object> summary(SourceRecord s) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", s.id());
        m.put("name", s.name());
        m.put("type", s.type());
        m.put("status", s.status());
        m.put("status_changed_at", s.statusChangedAt());
        m.put("last_success_at", s.lastSuccessAt());
        m.put("data_until", s.lastItemAt());
        m.put("enabled", s.enabled());
        Map<String, Object> display = display(s.config());
        if (!display.isEmpty()) {
            m.put("display", display);
        }
        if (s.statusDetail().hasNonNull("active_endpoint")) {
            m.put("active_endpoint", s.statusDetail().path("active_endpoint").asText());
        }
        return m;
    }

    /** 展示用的配置项（媒体名、地区、类别、标识色），只取白名单中的短文字，其余配置不外露。 */
    static Map<String, Object> display(com.fasterxml.jackson.databind.JsonNode config) {
        Map<String, Object> out = new LinkedHashMap<>();
        com.fasterxml.jackson.databind.JsonNode d = config == null ? null : config.path("display");
        if (d == null || !d.isObject()) {
            return out;
        }
        for (String k : DISPLAY_KEYS) {
            String v = d.path(k).isTextual() ? d.path(k).asText().strip() : null;
            if (v == null || v.isEmpty() || v.length() > 64) {
                continue;
            }
            if (k.equals("color") && !v.matches("#[0-9A-Fa-f]{6}")) {
                continue;
            }
            out.put(k, v);
        }
        return out;
    }

    static final String[] DISPLAY_KEYS = {"outlet", "outlet_ar", "region", "region_ar", "category", "color"};
}
