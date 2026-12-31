package com.basira.source.web;

import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.web.ApiResponse;
import com.basira.source.domain.SourceErrors;
import com.basira.source.situation.SituationService;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 态势总览地图的数据（第 13 章）。与信源状态相同，组织成员（工作台权限或上传权限）和系统管理员可以读取；只读，不审计。
 */
@RestController
public class SituationController {

    private final SituationService situation;

    public SituationController(SituationService situation) {
        this.situation = situation;
    }

    private static void requireReader() {
        var ctx = ContextHolder.require();
        if (Arrays.stream(StatusController.READERS).noneMatch(ctx::hasPermission)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED, Map.of("required", String.join("|", StatusController.READERS)));
        }
    }

    @GetMapping("/situation/config")
    public ApiResponse<Map<String, Object>> config() {
        requireReader();
        return ApiResponse.ok(situation.config());
    }

    /** 公开态势图层（fast：航空器、船只、卫星等，约 30 秒；slow：事件、设施、灾害等，约 2 分钟）。 */
    @GetMapping("/situation/live-data/{tier}")
    public ResponseEntity<byte[]> liveData(@PathVariable String tier, @RequestParam(required = false) Double n,
                                           @RequestParam(required = false) Double s, @RequestParam(required = false) Double e,
                                           @RequestParam(required = false) Double w,
                                           @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        requireReader();
        SituationService.Tier t = switch (tier) {
            case "fast" -> SituationService.Tier.FAST;
            case "slow" -> SituationService.Tier.SLOW;
            default -> throw new BasiraException(SourceErrors.BAD_TILE);
        };
        SituationService.Payload p = situation.liveData(t, n, s, e, w, ifNoneMatch);
        ResponseEntity.BodyBuilder b = ResponseEntity.status(p.status()).cacheControl(CacheControl.noCache()).eTag(p.etag());
        return p.body() == null ? b.build() : b.contentType(MediaType.APPLICATION_JSON).body(p.body());
    }

    @GetMapping("/situation/tiles/{z}/{x}/{y}.png")
    public ResponseEntity<byte[]> tile(@PathVariable int z, @PathVariable int x, @PathVariable int y) {
        requireReader();
        return bytes(situation.tile(z, x, y), "image/png");
    }

    @GetMapping("/situation/glyphs/{fontstack}/{range}.pbf")
    public ResponseEntity<byte[]> glyphs(@PathVariable String fontstack, @PathVariable String range) {
        requireReader();
        return bytes(situation.glyphs(fontstack, range), "application/x-protobuf");
    }

    private static ResponseEntity<byte[]> bytes(SituationService.Payload p, String fallbackType) {
        // 浏览器可以缓存一天（私有缓存：响应需要登录才能取到）
        return ResponseEntity.ok().cacheControl(CacheControl.maxAge(1, TimeUnit.DAYS).cachePrivate())
                .contentType(MediaType.parseMediaType(p.contentType() == null ? fallbackType : p.contentType()))
                .body(p.body());
    }
}
