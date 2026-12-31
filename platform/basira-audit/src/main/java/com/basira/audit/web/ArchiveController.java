package com.basira.audit.web;

import com.basira.audit.archive.ArchiveService;
import com.basira.audit.domain.AuditErrors;
import com.basira.audit.query.AccessAudit;
import com.basira.sdk.audit.AuditEvent;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 归档（第 7 章）：查看归档清单、立即执行到期归档、恢复某月归档并查看（安全审计员）。 */
@RestController
public class ArchiveController {

    private final ArchiveService archives;
    private final AccessAudit access;

    public ArchiveController(ArchiveService archives, AccessAudit access) {
        this.archives = archives;
        this.access = access;
    }

    @GetMapping("/archives")
    @RequirePermission("audit.archive:manage")
    public ApiResponse<Map<String, Object>> list() {
        return ApiResponse.ok(Map.of("enabled", archives.available(), "due",
                archives.dueMonths().stream().map(d -> YearMonth.from(d).toString()).toList(), "items", archives.list()));
    }

    /** 立即归档所有满保留期的月份（平时每天自动执行）。 */
    @PostMapping("/archives/run")
    @RequirePermission("audit.archive:manage")
    @Audited(action = "audit.archive:run", objectType = "archive", objectId = "'due'")
    public ApiResponse<List<Map<String, Object>>> run() {
        if (!archives.available()) {
            throw new BasiraException(AuditErrors.STORE_UNAVAILABLE);
        }
        return ApiResponse.ok(archives.archiveDue());
    }

    @PostMapping("/archives/{month}/restore")
    @RequirePermission("audit.archive:manage")
    @Audited(action = "audit.archive:restore", objectType = "archive", objectId = "#month")
    public ApiResponse<Map<String, Object>> restore(@PathVariable String month) {
        return ApiResponse.ok(archives.restore(month(month)));
    }

    @GetMapping("/archives/{month}/records")
    @RequirePermission("audit.archive:manage")
    public ApiResponse<List<Map<String, Object>>> records(@PathVariable String month,
                                                          @RequestParam(name = "actor_id", required = false) String actorId,
                                                          @RequestParam(required = false) String action,
                                                          @RequestParam(name = "org_id", required = false) String orgId,
                                                          @RequestParam(defaultValue = "100") int limit,
                                                          @RequestParam(defaultValue = "0") int offset) {
        LocalDate m = month(month);
        var rows = archives.restored(m, ContextHolder.require().actorId(), blank(actorId), blank(action), blank(orgId),
                limit, offset);
        access.record("audit.archive:read", "archive", month, AuditEvent.Outcome.SUCCESS, null,
                Map.of("actor_id", String.valueOf(actorId), "action", String.valueOf(action), "org_id", String.valueOf(orgId)));
        return ApiResponse.ok(rows);
    }

    private static LocalDate month(String s) {
        try {
            return YearMonth.parse(s).atDay(1);
        } catch (Exception e) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.archive.bad_month"));
        }
    }

    private static String blank(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
