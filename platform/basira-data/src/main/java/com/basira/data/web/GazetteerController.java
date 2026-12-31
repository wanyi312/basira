package com.basira.data.web;

import com.basira.data.geo.Gazetteer;
import com.basira.data.graph.GraphService;
import com.basira.data.support.Guard;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 离线地名库（公共参考数据）与实体坐标候选（doc/航迹参与交叉印证设计.md 3.1）。 */
@RestController
public class GazetteerController {

    private final Gazetteer gazetteer;
    private final GraphService graph;

    public GazetteerController(Gazetteer gazetteer, GraphService graph) {
        this.gazetteer = gazetteer;
        this.graph = graph;
    }

    /** 版本、条数、数据来源与许可（署名用）。 */
    @RequirePermission("data.content:read")
    @GetMapping("/gazetteer/info")
    public ApiResponse<Map<String, Object>> info() {
        return ApiResponse.ok(gazetteer.info());
    }

    /** 按名称、别名、ICAO/IATA 代码查地点，最多 50 条。 */
    @RequirePermission("data.content:read")
    @GetMapping("/gazetteer/search")
    public ApiResponse<List<Map<String, Object>>> search(@RequestParam String q, @RequestParam(defaultValue = "20") int limit) {
        Guard.dataOrg();
        if (q.length() > 200) {
            q = q.substring(0, 200);
        }
        return ApiResponse.ok(gazetteer.search(q, limit).stream().map(Gazetteer.Place::view).toList());
    }

    /** 实体的地名库候选；{@code auto} 为可以自动采用的一条（没有则为空）。 */
    @RequirePermission("data.content:read")
    @GetMapping("/graph/entities/{id}/geo-candidates")
    public ApiResponse<Map<String, Object>> candidates(@PathVariable String id) {
        return ApiResponse.ok(graph.geoCandidates(id));
    }
}
