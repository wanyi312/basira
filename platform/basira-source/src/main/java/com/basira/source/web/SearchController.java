package com.basira.source.web;

import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import com.basira.source.search.SearchService;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 按需搜索（工作台经网关直接调用，用户令牌）。 */
@RestController
public class SearchController {

    public record SearchInput(String sourceId, String query, Integer limit) {
    }

    private final SearchService searches;

    public SearchController(SearchService searches) {
        this.searches = searches;
    }

    @RequirePermission("source.search:execute")
    @GetMapping("/search-sources")
    public ApiResponse<List<Map<String, Object>>> sources() {
        return ApiResponse.ok(searches.sources());
    }

    @RequirePermission("source.search:execute")
    @Audited(action = "source.search:execute", objectType = "search", objectId = "#result.data['id']")
    @PostMapping("/searches")
    public ApiResponse<Map<String, Object>> search(@RequestBody SearchInput in) {
        return ApiResponse.ok(searches.search(ctx(), in.sourceId(), in.query(), in.limit()));
    }

    @RequirePermission("source.search:execute")
    @GetMapping("/searches")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(defaultValue = "false") boolean all) {
        BasiraContext c = ctx();
        return ApiResponse.ok(searches.list(c, all && c.hasPermission("source.search:review")));
    }

    @RequirePermission("source.search:execute")
    @GetMapping("/searches/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        BasiraContext c = ctx();
        return ApiResponse.ok(searches.get(c, id, c.hasPermission("source.search:review")));
    }

    private static BasiraContext ctx() {
        return ContextHolder.current().orElseThrow();
    }
}
