package com.basira.audit.web;

import com.basira.audit.chain.AnchorService;
import com.basira.audit.chain.ChainVerifier;
import com.basira.audit.config.AuditProperties;
import com.basira.audit.domain.AuditErrors;
import com.basira.audit.query.Scope;
import com.basira.audit.support.Sql;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 完整性：手动校验、校验记录、锚点、序号断档（第 2、5 章）。只对安全审计员开放。 */
@RestController
public class IntegrityController {

    private final ChainVerifier verifier;
    private final AnchorService anchors;
    private final JdbcTemplate jdbc;
    private final AuditProperties props;

    public IntegrityController(ChainVerifier verifier, AnchorService anchors, JdbcTemplate jdbc, AuditProperties props) {
        this.verifier = verifier;
        this.anchors = anchors;
        this.jdbc = jdbc;
        this.props = props;
    }

    @RequirePermission(Scope.READ_PLATFORM)
    @PostMapping("/verifications")
    @Audited(action = "audit.chain:verify", objectType = "verification", objectId = "#result.data['id']")
    public ApiResponse<Map<String, Object>> verify(@RequestBody Map<String, Object> body) {
        Instant from;
        Instant to;
        try {
            from = Instant.parse(String.valueOf(body.get("from")));
            to = Instant.parse(String.valueOf(body.get("to")));
        } catch (Exception e) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", "from/to"));
        }
        if (!to.isAfter(from) || Duration.between(from, to).toDays() > props.getQuery().getMaxVerifyDays()) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.range", props.getQuery().getMaxVerifyDays()));
        }
        return ApiResponse.ok(verifier.verify(from, to, ContextHolder.require().actorId()));
    }

    @RequirePermission(Scope.READ_PLATFORM)
    @GetMapping("/verifications")
    public ApiResponse<List<Map<String, Object>>> verifications(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(jdbc.query("SELECT * FROM au_verification ORDER BY id DESC LIMIT ?", (rs, i) -> Map.of(
                "id", rs.getLong("id"), "scope_from", Sql.iso(rs, "scope_from"), "scope_to", Sql.iso(rs, "scope_to"),
                "triggered_by", rs.getString("triggered_by"), "result", rs.getString("result"),
                "detail", Sql.map(rs, "detail"), "finished_at", Sql.iso(rs, "finished_at")), Math.max(1, Math.min(200, limit))));
    }

    @RequirePermission(Scope.READ_PLATFORM)
    @GetMapping("/anchors")
    public ApiResponse<List<Map<String, Object>>> anchors(@RequestParam(defaultValue = "31") int limit) {
        return ApiResponse.ok(anchors.list(limit));
    }

    @RequirePermission(Scope.READ_PLATFORM)
    @GetMapping("/gaps")
    public ApiResponse<List<Map<String, Object>>> gaps(@RequestParam(defaultValue = "false") boolean all) {
        return ApiResponse.ok(jdbc.query("SELECT * FROM au_gap " + (all ? "" : "WHERE resolved_at IS NULL ")
                + "ORDER BY detected_at DESC LIMIT 200", (rs, i) -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("producer_instance", rs.getString("producer_instance"));
                    m.put("expected_seq", rs.getLong("expected_seq"));
                    m.put("received_seq", rs.getLong("received_seq"));
                    m.put("detected_at", Sql.iso(rs, "detected_at"));
                    m.put("resolved_at", Sql.iso(rs, "resolved_at"));
                    m.put("alerted_at", Sql.iso(rs, "alerted_at"));
                    return m;
                }));
    }
}
