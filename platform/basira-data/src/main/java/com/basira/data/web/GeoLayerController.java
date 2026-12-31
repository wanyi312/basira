package com.basira.data.web;

import com.basira.data.geo.GeoLayerService;
import com.basira.sdk.web.ApiResponse;
import com.basira.sdk.security.RequirePermission;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 地理栅格图层（如导航精度降级比例）。 */
@RestController
public class GeoLayerController {

    private final GeoLayerService layers;

    public GeoLayerController(GeoLayerService layers) {
        this.layers = layers;
    }

    @RequirePermission("data.raw:write")
    @PutMapping("/geo-layers/{layer}/days/{day}")
    public ApiResponse<Map<String, Object>> put(@PathVariable String layer, @PathVariable String day,
                                                @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(layers.put(layer, day, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/geo-layers/{layer}/days")
    public ApiResponse<List<Map<String, Object>>> days(@PathVariable String layer) {
        return ApiResponse.ok(layers.days(layer));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/geo-layers/{layer}")
    public ApiResponse<Map<String, Object>> cells(@PathVariable String layer, @RequestParam String day,
                                                  @RequestParam(name = "min_ratio", required = false) Double minRatio,
                                                  @RequestParam(required = false) String bbox,
                                                  @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(layers.cells(layer, day, minRatio, bbox, limit));
    }
}
