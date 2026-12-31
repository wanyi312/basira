package com.basira.data.web;

import com.basira.data.domain.DataErrors;
import com.basira.data.track.TrackStore;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class TrackController {

    private final TrackStore tracks;

    public TrackController(TrackStore tracks) {
        this.tracks = tracks;
    }

    /** 补采：每批不超过 5000 个点。 */
    @RequirePermission("data.raw:write")
    @PostMapping("/track-points:batch")
    @SuppressWarnings("unchecked")
    public ApiResponse<Map<String, Object>> batch(@RequestBody Map<String, Object> body) {
        Object pts = body.get("points");
        return ApiResponse.ok(tracks.batch(pts instanceof List<?> l ? (List<Map<String, Object>>) l : null));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/tracks/{trackKey}/points")
    public ApiResponse<Map<String, Object>> points(@PathVariable String trackKey, @RequestParam String from,
                                                   @RequestParam String to) {
        return ApiResponse.ok(tracks.points(trackKey, time(from), time(to)));
    }

    /** 保留一段航迹（业务服务在告警、图谱证据引用航迹时调用），航迹点到期删除后仍可查看。 */
    @RequirePermission("data.graph:write")
    @PostMapping("/tracks/{trackKey}/segments")
    public ApiResponse<Map<String, Object>> retain(@PathVariable String trackKey, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(tracks.retain(trackKey, body));
    }

    /** {@code bbox=最小经度,最小纬度,最大经度,最大纬度}。 */
    @RequirePermission("data.content:read")
    @GetMapping("/tracks")
    public ApiResponse<Map<String, Object>> area(@RequestParam String bbox, @RequestParam String from, @RequestParam String to) {
        String[] p = bbox.split(",");
        if (p.length != 4) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "bbox"));
        }
        try {
            return ApiResponse.ok(tracks.area(Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2]),
                    Double.parseDouble(p[3]), time(from), time(to)));
        } catch (NumberFormatException e) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "bbox"));
        }
    }

    static Instant time(String s) {
        try {
            return s == null ? null : Instant.parse(s);
        } catch (DateTimeParseException e) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", s));
        }
    }
}
