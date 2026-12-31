package com.basira.data.web;

import com.basira.data.graph.AssessmentService;
import com.basira.data.graph.GraphQuery;
import com.basira.data.graph.GraphService;
import com.basira.data.search.SearchService;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 图谱、研判结论、检索（《数据知识服务详细设计》5.2）。 */
@RestController
public class GraphController {

    private final GraphService graph;
    private final GraphQuery query;
    private final AssessmentService assessments;
    private final SearchService search;

    private final com.basira.data.graph.Correlations correlations;

    public GraphController(GraphService graph, GraphQuery query, AssessmentService assessments, SearchService search,
                           com.basira.data.graph.Correlations correlations) {
        this.correlations = correlations;
        this.graph = graph;
        this.query = query;
        this.assessments = assessments;
        this.search = search;
    }

    @RequirePermission("data.graph:write")
    @PostMapping("/graph/changes")
    public ApiResponse<Map<String, Object>> changes(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(graph.changes(body));
    }

    @RequirePermission("data.graph:promote")
    @PostMapping("/graph/promote")
    @Audited(action = "data.graph:promote", objectType = "approval", objectId = "#result.data['approval_id']")
    public ApiResponse<Map<String, Object>> promote(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(graph.promote(body));
    }

    @RequirePermission("data.graph:promote")
    @PostMapping("/graph/demote")
    @Audited(action = "data.graph:demote", objectType = "graph_object", objectId = "#body['id']")
    public ApiResponse<Map<String, Object>> demote(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(graph.demote(body));
    }

    @RequirePermission("data.graph:write")
    @PostMapping("/graph/entities/{id}/merge")
    @Audited(action = "data.graph:merge", objectType = "entity", objectId = "#id")
    public ApiResponse<Map<String, Object>> merge(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(graph.merge(id, body));
    }

    @RequirePermission("data.graph:write")
    @PostMapping("/graph/entities/{id}/split")
    @Audited(action = "data.graph:split", objectType = "entity", objectId = "#id")
    public ApiResponse<Map<String, Object>> split(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(graph.split(id, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/entities/{id}/merges")
    public ApiResponse<List<Map<String, Object>>> merges(@PathVariable String id) {
        return ApiResponse.ok(graph.merges(id));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/entities/{id}")
    public ApiResponse<Map<String, Object>> entity(@PathVariable String id) {
        return ApiResponse.ok(query.entity(id));
    }

    /** 可能与该实体是同一目标的实体（doc/实体手工合并设计.md 第 10 节）。 */
    @RequirePermission("data.content:read")
    @PostMapping("/graph/entities/{id}/similar")
    public ApiResponse<List<Map<String, Object>>> similar(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(query.similar(id, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/relations/{id}")
    public ApiResponse<Map<String, Object>> relation(@PathVariable String id) {
        return ApiResponse.ok(query.relation(id));
    }

    /** 实体的属性值，按来源（评审 R5-P04）；{@code include_retracted=true} 时包括已撤回的。 */
    @RequirePermission("data.content:read")
    @GetMapping("/graph/entities/{id}/property-values")
    public ApiResponse<List<Map<String, Object>>> propertyValues(@PathVariable String id,
                                                                 @RequestParam(name = "include_retracted", defaultValue = "false") boolean all) {
        return ApiResponse.ok(graph.propertyValues(id, all));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/entities/{id}/versions")
    public ApiResponse<List<Map<String, Object>>> entityVersions(@PathVariable String id) {
        return ApiResponse.ok(query.versions("entity", id));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/relations/{id}/versions")
    public ApiResponse<List<Map<String, Object>>> relationVersions(@PathVariable String id) {
        return ApiResponse.ok(query.versions("relation", id));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/resolve")
    public ApiResponse<List<Map<String, Object>>> resolve(@RequestParam(required = false) List<String> keys,
                                                          @RequestParam(required = false) List<String> names,
                                                          @RequestParam(required = false) String type,
                                                          @RequestParam(name = "include_denied", defaultValue = "false") boolean includeDenied) {
        return ApiResponse.ok(query.resolve(keys, names, type, includeDenied));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/entities")
    public ApiResponse<Map<String, Object>> entities(@RequestParam(required = false) String q,
                                                     @RequestParam(required = false) String type,
                                                     @RequestParam(required = false) String org,
                                                     @RequestParam(defaultValue = "0") int offset,
                                                     @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(query.listEntities(q, type, org, offset, limit));
    }

    @RequirePermission("data.content:read")
    @PostMapping("/graph/subgraph")
    public ApiResponse<Map<String, Object>> subgraph(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(query.subgraph(body));
    }

    @RequirePermission("data.content:read")
    @PostMapping("/graph/paths")
    public ApiResponse<Map<String, Object>> paths(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(query.paths(body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/graph/timeline")
    public ApiResponse<List<Map<String, Object>>> timeline(@RequestParam("entity_id") String entityId,
                                                           @RequestParam(required = false) String from,
                                                           @RequestParam(required = false) String to) {
        return ApiResponse.ok(query.timeline(entityId, TrackController.time(from), TrackController.time(to)));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/graph")
    public ApiResponse<Map<String, Object>> assetGraph(@PathVariable String id) {
        return ApiResponse.ok(query.assetGraph(id));
    }

    /** 情报关联推荐（doc/情报关联推荐设计.md）：{@code {asset_ids?, hours?}}。 */
    @RequirePermission("data.content:read")
    @PostMapping("/assets/correlations")
    public ApiResponse<Map<String, Object>> correlations(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> b = body == null ? Map.of() : body;
        List<String> ids = null;
        if (b.get("asset_ids") != null) {
            if (!(b.get("asset_ids") instanceof List<?> l) || !l.stream().allMatch(String.class::isInstance)) {
                throw com.basira.data.graph.Correlations.bad("asset_ids");
            }
            ids = l.stream().map(String.class::cast).toList();
        }
        Integer hours = null;
        if (b.get("hours") != null) {
            if (!(b.get("hours") instanceof Number n)) {
                throw com.basira.data.graph.Correlations.bad("hours");
            }
            hours = n.intValue();
        }
        List<String> types = null;
        if (b.get("source_types") != null) {
            if (!(b.get("source_types") instanceof List<?> l) || !l.stream().allMatch(String.class::isInstance)) {
                throw com.basira.data.graph.Correlations.bad("source_types");
            }
            types = l.stream().map(String.class::cast).toList();
        }
        return ApiResponse.ok(correlations.correlate(ids, hours, types));
    }

    /** 同一事件的其他报道（跨平台同发现，doc/跨平台同发现设计.md）。 */
    @RequirePermission("data.content:read")
    @GetMapping("/assets/{id}/same-event")
    public ApiResponse<Map<String, Object>> sameEvent(@PathVariable String id, @RequestParam(required = false) Integer hours) {
        return ApiResponse.ok(correlations.sameEvent(id, hours));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/lineage/{type}/{id}")
    public ApiResponse<Map<String, Object>> lineage(@PathVariable String type, @PathVariable String id) {
        return ApiResponse.ok(query.lineage(type, id));
    }

    @RequirePermission("data.graph:write")
    @PostMapping("/assessments")
    public ApiResponse<Map<String, Object>> createAssessment(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assessments.create(body));
    }

    @RequirePermission("data.graph:write")
    @PutMapping("/assessments/{id}")
    public ApiResponse<Map<String, Object>> updateAssessment(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assessments.update(id, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assessments")
    public ApiResponse<List<Map<String, Object>>> listAssessments(@RequestParam(required = false) String q,
                                                                  @RequestParam(required = false) String likelihood,
                                                                  @RequestParam(required = false) String confidence) {
        return ApiResponse.ok(assessments.list(q, likelihood, confidence));
    }

    /** 作者复核依据后更新依据快照（评审 Z33）。 */
    @RequirePermission("data.graph:write")
    @PostMapping("/assessments/{id}/rebaseline")
    public ApiResponse<Map<String, Object>> rebaseline(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(assessments.rebaseline(id, body));
    }

    @RequirePermission("data.content:read")
    @GetMapping("/assessments/{id}")
    public ApiResponse<Map<String, Object>> getAssessment(@PathVariable String id) {
        return ApiResponse.ok(assessments.get(id));
    }

    @RequirePermission("data.content:read")
    @PostMapping("/search")
    public ApiResponse<Map<String, Object>> search(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(search.search(body));
    }
}
