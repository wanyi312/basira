package com.basira.biz.web;

import com.basira.biz.support.Json;
import com.basira.biz.track.TrackFeatureStore;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 航迹特征（公共数据，doc/航迹参与交叉印证设计.md 3.3）。时间段最长 31 天。 */
@RestController
public class TrackFeatureController {

    private static final java.util.regex.Pattern KEY = java.util.regex.Pattern.compile("[A-Za-z0-9]{1,32}");
    private final TrackFeatureStore features;

    public TrackFeatureController(TrackFeatureStore features) {
        this.features = features;
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/track-features/{key}")
    public ApiResponse<List<Map<String, Object>>> list(@PathVariable String key, @RequestParam String from, @RequestParam String to) {
        if (!KEY.matcher(key).matches()) {
            throw Json.bad("key");
        }
        Instant f;
        Instant t;
        try {
            f = Instant.parse(from);
            t = Instant.parse(to);
        } catch (RuntimeException e) {
            throw Json.bad("from");
        }
        if (t.isBefore(f) || Duration.between(f, t).compareTo(Duration.ofDays(31)) > 0) {
            throw Json.bad("to");
        }
        return ApiResponse.ok(features.list(key, f, t));
    }
}
