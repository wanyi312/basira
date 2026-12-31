package com.basira.audit.web;

import com.basira.audit.export.ExportService;
import com.basira.audit.query.QueryService;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 审计记录的检索、详情、调用链、统计、导出（第 4 章）。三个查看权限点任一即可调用，范围在服务中按权限点确定；
 * 每次调用由服务写安全级别的审计记录（不用 {@code @Audited}，它只能写普通或敏感级别）。
 */
@RestController
public class RecordController {

    private final QueryService query;
    private final ExportService exports;

    public RecordController(QueryService query, ExportService exports) {
        this.query = query;
        this.exports = exports;
    }

    @PostMapping("/records:search")
    public ApiResponse<Map<String, Object>> search(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(query.search(body));
    }

    @GetMapping("/records/{auditId}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String auditId) {
        return ApiResponse.ok(query.get(auditId));
    }

    @GetMapping("/traces/{traceId}")
    public ApiResponse<List<Map<String, Object>>> trace(@PathVariable String traceId) {
        return ApiResponse.ok(query.trace(traceId));
    }

    @PostMapping("/stats")
    public ApiResponse<Map<String, Object>> stats(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(query.stats(body));
    }

    @PostMapping("/exports")
    public ApiResponse<Map<String, Object>> export(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(exports.request(body));
    }

    @GetMapping("/exports/{id}")
    public ApiResponse<Map<String, Object>> exportStatus(@PathVariable String id) {
        return ApiResponse.ok(exports.get(id));
    }
}
