package com.basira.data.web;

import com.basira.data.projection.ProjectionQueue;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 投影的运维接口（系统管理员，管理台“投影”页）：查看积压、全量重建。 */
@RestController
public class AdminController {

    private final ProjectionQueue queue;
    private final TransactionTemplate tx;

    public AdminController(ProjectionQueue queue, TransactionTemplate tx) {
        this.queue = queue;
        this.tx = tx;
    }

    @RequirePermission("data.projection:manage")
    @GetMapping("/admin/projections")
    public ApiResponse<Map<String, Object>> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("elasticsearch", queue.esEnabled());
        m.put("neo4j", queue.neo4jEnabled());
        m.put("backlog", queue.backlog());
        return ApiResponse.ok(m);
    }

    /** 全量重建（索引损坏、映射变化后）：为全部对象登记，后台逐条写入。{@code target}：es 或 neo4j。 */
    @RequirePermission("data.projection:manage")
    @PostMapping("/admin/projections/rebuild")
    @Audited(action = "data.projection:rebuild", objectType = "projection", objectId = "#body.get('target')", sensitive = true)
    public ApiResponse<Map<String, Object>> rebuild(@RequestBody Map<String, Object> body) {
        String target = String.valueOf(body.get("target"));
        if (!List.of("es", "neo4j").contains(target) || ("es".equals(target) && !queue.esEnabled())
                || ("neo4j".equals(target) && !queue.neo4jEnabled())) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "target"));
        }
        int n = tx.execute(s -> queue.rebuild(target));
        return ApiResponse.ok(Map.of("target", target, "queued", n));
    }
}
