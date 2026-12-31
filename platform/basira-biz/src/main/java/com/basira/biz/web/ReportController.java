package com.basira.biz.web;

import com.basira.biz.report.ReportService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.security.ServiceOnly;
import com.basira.sdk.web.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 报告与报告模板（第 6 章）；跨组织查看快照（内部，通知交付服务）。 */
@RestController
public class ReportController {

    private final ReportService reports;

    public ReportController(ReportService reports) {
        this.reports = reports;
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/report-templates")
    public ApiResponse<List<Map<String, Object>>> templates() {
        return ApiResponse.ok(reports.templates());
    }

    @RequirePermission(ReportService.TEMPLATE_MANAGE)
    @PostMapping("/report-templates")
    @Audited(action = "biz.report-template:create", objectType = "report_template", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> createTemplate(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(reports.saveTemplate(null, body));
    }

    @RequirePermission(ReportService.TEMPLATE_MANAGE)
    @PutMapping("/report-templates/{id}")
    @Audited(action = "biz.report-template:edit", objectType = "report_template", objectId = "#id")
    public ApiResponse<Map<String, Object>> updateTemplate(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(reports.saveTemplate(id, body));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/reports")
    public ApiResponse<List<Map<String, Object>>> list(@RequestParam(required = false) String status) {
        return ApiResponse.ok(reports.list(status));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/reports/{id}")
    public ApiResponse<Map<String, Object>> get(@PathVariable String id) {
        return ApiResponse.ok(reports.get(id));
    }

    @RequirePermission(ReportService.EDIT)
    @PostMapping("/reports")
    @Audited(action = "biz.report:create", objectType = "report", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(reports.create(body));
    }

    @RequirePermission(ReportService.EDIT)
    @PutMapping("/reports/{id}")
    @Audited(action = "biz.report:edit", objectType = "report", objectId = "#id")
    public ApiResponse<Map<String, Object>> update(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(reports.update(id, body));
    }

    @RequirePermission(ReportService.SUBMIT)
    @PostMapping("/reports/{id}:submit")
    @Audited(action = "biz.report:submit", objectType = "report", objectId = "#id")
    public ApiResponse<Map<String, Object>> submit(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(reports.submit(id, body == null ? Map.of() : body));
    }

    @RequirePermission(ReportService.SUBMIT)
    @PostMapping("/reports/{id}:publish")
    @Audited(action = "biz.report:publish", objectType = "report", objectId = "#id")
    public ApiResponse<Map<String, Object>> publish(@PathVariable String id, @RequestBody(required = false) Map<String, Object> body) {
        return ApiResponse.ok(reports.publish(id, body == null ? Map.of() : body));
    }

    @RequirePermission(ReportService.REVOKE)
    @PostMapping("/reports/{id}:revoke")
    @Audited(action = "biz.report:revoke", objectType = "report", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> revoke(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(reports.revoke(id, body));
    }

    @RequirePermission(ReportService.SUBMIT)
    @PostMapping("/reports/{id}:archive")
    @Audited(action = "biz.report:archive", objectType = "report", objectId = "#id")
    public ApiResponse<Map<String, Object>> archive(@PathVariable String id) {
        return ApiResponse.ok(reports.archive(id));
    }

    @RequirePermission(ReportService.CROSS_ORG)
    @PostMapping("/reports/{id}:cross-org")
    @Audited(action = "biz.report:cross-org-submit", objectType = "report", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> crossOrg(@PathVariable String id, @RequestBody Map<String, Object> body) {
        return ApiResponse.ok(reports.crossOrg(id, body));
    }

    @RequirePermission("biz.workbench:read")
    @GetMapping("/reports/{id}/snapshot")
    public ApiResponse<Map<String, Object>> snapshot(@PathVariable String id) {
        return ApiResponse.ok(reports.snapshot(id, null));
    }

    @RequirePermission(ReportService.EXPORT)
    @GetMapping("/reports/{id}/snapshot.pdf")
    @Audited(action = "biz.report:export", objectType = "report", objectId = "#id", sensitive = true)
    public ResponseEntity<byte[]> exportPdf(@PathVariable String id) {
        return pdf(id, reports.snapshotPdf(id, null));
    }

    @RequirePermission(ReportService.EXPORT)
    @GetMapping("/reports/{id}/snapshot.docx")
    @Audited(action = "biz.report:export", objectType = "report", objectId = "#id", sensitive = true)
    public ResponseEntity<byte[]> exportDocx(@PathVariable String id) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.wordprocessingml.document"))
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + id + ".docx\"").body(reports.snapshotDocx(id));
    }

    @ServiceOnly("svc:basira-ntf")
    @GetMapping("/internal/reports/{id}/snapshot")
    public ApiResponse<Map<String, Object>> internalSnapshot(@PathVariable String id, @RequestParam("grant_id") String grantId) {
        return ApiResponse.ok(reports.snapshot(id, grantId));
    }

    @ServiceOnly("svc:basira-data")
    @GetMapping("/internal/reports/{id}/text")
    public ApiResponse<Map<String, Object>> internalText(@PathVariable String id) {
        return ApiResponse.ok(reports.publishedText(id));
    }

    @ServiceOnly("svc:basira-ntf")
    @GetMapping("/internal/reports/{id}/snapshot.pdf")
    public ResponseEntity<byte[]> internalPdf(@PathVariable String id, @RequestParam("grant_id") String grantId) {
        return pdf(id, reports.snapshotPdf(id, grantId));
    }

    private static ResponseEntity<byte[]> pdf(String id, byte[] bytes) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + id + ".pdf\"").body(bytes);
    }
}
