package com.basira.audit.alert;

import com.basira.audit.domain.AuditErrors;
import com.basira.audit.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 告警规则的开关和阈值（规则本身内置在代码中，第 6 章）。 */
public class RuleSettings {

    public record Setting(String code, boolean enabled, Integer threshold, Integer windowMinutes) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RuleSettings(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public Optional<Setting> get(String code) {
        return jdbc.query("SELECT * FROM au_rule_setting WHERE rule_code = ?", (rs, i) -> new Setting(rs.getString("rule_code"),
                rs.getBoolean("enabled"), Sql.integer(rs, "threshold"), Sql.integer(rs, "window_minutes")), code)
                .stream().findFirst().filter(Setting::enabled);
    }

    public List<Map<String, Object>> list() {
        return jdbc.query("SELECT * FROM au_rule_setting ORDER BY rule_code", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("rule_code", rs.getString("rule_code"));
            m.put("enabled", rs.getBoolean("enabled"));
            m.put("threshold", Sql.integer(rs, "threshold"));
            m.put("window_minutes", Sql.integer(rs, "window_minutes"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            m.put("updated_by", rs.getString("updated_by"));
            return m;
        });
    }

    /** 调整阈值。审计链异常（SEC-AUDIT-CHAIN）和事件缺失（SEC-AUDIT-GAP）不能关闭。 */
    @Transactional
    public Map<String, Object> update(String code, Map<String, Object> body) {
        List<Integer> exists = jdbc.query("SELECT 1 FROM au_rule_setting WHERE rule_code = ? FOR UPDATE", (rs, i) -> 1, code);
        if (exists.isEmpty()) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", "rule_code"));
        }
        Boolean enabled = body.get("enabled") instanceof Boolean b ? b : null;
        if (Boolean.FALSE.equals(enabled) && (code.equals("SEC-AUDIT-CHAIN") || code.equals("SEC-AUDIT-GAP"))) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.rule.mandatory", code));
        }
        Integer threshold = num(body, "threshold", 1, 1_000_000);
        Integer window = num(body, "window_minutes", 1, 10_080);
        jdbc.update("""
                UPDATE au_rule_setting SET enabled = coalesce(?, enabled), threshold = coalesce(?, threshold),
                  window_minutes = coalesce(?, window_minutes), updated_at = ?, updated_by = ? WHERE rule_code = ?""",
                enabled, threshold, window, Sql.ts(clock.instant()), ContextHolder.require().actorId(), code);
        return list().stream().filter(m -> code.equals(m.get("rule_code"))).findFirst().orElseThrow();
    }

    private static Integer num(Map<String, Object> b, String key, int min, int max) {
        if (!b.containsKey(key)) {
            return null;
        }
        if (!(b.get(key) instanceof Number n) || n.intValue() < min || n.intValue() > max) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", key));
        }
        return n.intValue();
    }
}
