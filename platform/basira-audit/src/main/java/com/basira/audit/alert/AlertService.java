package com.basira.audit.alert;

import com.basira.audit.domain.AuditErrors;
import com.basira.audit.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 安全告警（第 6 章）：写入 {@code au_security_alert} 并发出 {@code audit.alert}（主题 {@code audit.alerts}），
 * 由通知交付服务通知安全管理员、安全审计员（紧急级别加系统管理员，只含“审计异常”这类标题，不含审计内容）。
 * 同一规则、同一对象在窗口内已有未关闭的告警时不重复告警。
 */
public class AlertService {

    public static final String TOPIC = "audit.alerts";
    private static final Map<String, String> TITLES = Map.ofEntries(
            Map.entry("SEC-LOGIN-FAIL", "登录连续失败"),
            Map.entry("SEC-LOGIN-SPRAY", "同一地址尝试登录多个账号"),
            Map.entry("SEC-ADMIN-NEW-IP", "管理员从新的地址登录"),
            Map.entry("SEC-OFF-HOURS", "非工作时间的权限或安全设置变更"),
            Map.entry("SEC-BULK-EXPORT", "导出次数异常"),
            Map.entry("SEC-DENIED-BURST", "权限拒绝次数异常"),
            Map.entry("SEC-DELEGATION", "代管访问开始"),
            Map.entry("SEC-CROSS-ORG", "使用了跨组织访问例外"),
            Map.entry("SEC-AUDIT-GAP", "审计事件缺失"),
            Map.entry("SEC-AUDIT-CHAIN", "审计数据校验失败"),
            Map.entry("SEC-AUDIT-STORAGE", "审计存储空间不足"),
            Map.entry("SEC-AUDIT-MALFORMED", "收到结构不合格的审计事件"));

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final Clock clock;

    public AlertService(JdbcTemplate jdbc, EventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
    }

    /**
     * 在当前事务中创建告警（调用方须已开启事务，并以平台组织的服务身份执行）。
     * @param dedupWindow 窗口内同一规则、同一对象已有未关闭的告警时跳过；为空表示每次都告警
     */
    public Optional<String> raise(String rule, String severity, Map<String, Object> subject, String subjectKey,
                                  List<String> recordIds, Duration dedupWindow) {
        Instant now = clock.instant();
        String key = subjectKey.length() > 160 ? subjectKey.substring(0, 160) : subjectKey;
        if (dedupWindow != null) {
            Integer open = jdbc.queryForObject("""
                    SELECT count(*) FROM au_security_alert WHERE rule_code = ? AND subject_key = ? AND status <> 'CLOSED'
                      AND created_at >= ?""", Integer.class, rule, key, Sql.ts(now.minus(dedupWindow)));
            if (open != null && open > 0) {
                return Optional.empty();
            }
        }
        String id = Ids.next("SAL");
        jdbc.update("""
                INSERT INTO au_security_alert (id, rule_code, severity, subject, subject_key, record_ids, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)""", id, rule, severity, Sql.jsonb(subject), key,
                Sql.array(recordIds), Sql.ts(now), Sql.ts(now));
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("alert_id", id);
        d.put("rule_code", rule);
        d.put("severity", severity);
        d.put("title", TITLES.getOrDefault(rule, rule));
        events.publish(TOPIC, id, "audit.alert", d);
        return Optional.of(id);
    }

    public List<Map<String, Object>> list(String status, int limit) {
        int n = Math.max(1, Math.min(200, limit));
        return status == null
                ? jdbc.query("SELECT * FROM au_security_alert ORDER BY created_at DESC LIMIT ?", (rs, i) -> view(rs), n)
                : jdbc.query("SELECT * FROM au_security_alert WHERE status = ? ORDER BY created_at DESC LIMIT ?",
                        (rs, i) -> view(rs), status, n);
    }

    /** 确认、关闭。处理过程由接口上的 {@code @Audited} 作为新的审计记录写入，告警本身只改状态。 */
    @Transactional
    public Map<String, Object> handle(String id, String target, Map<String, Object> body) {
        List<Map<String, Object>> cur = jdbc.query("SELECT * FROM au_security_alert WHERE id = ? FOR UPDATE",
                (rs, i) -> view(rs), id);
        if (cur.isEmpty()) {
            throw new BasiraException(AuditErrors.ALERT_NOT_FOUND);
        }
        String status = (String) cur.get(0).get("status");
        boolean ok = "ACKNOWLEDGED".equals(target) ? "OPEN".equals(status) : !"CLOSED".equals(status);
        if (!ok) {
            throw new BasiraException(AuditErrors.STATE, Msg.of("audit.alert.state", status));
        }
        String note = body != null && body.get("note") instanceof String s ? (s.length() > 2000 ? s.substring(0, 2000) : s) : null;
        jdbc.update("""
                UPDATE au_security_alert SET status = ?, handled_by = ?, note = coalesce(?, note), updated_at = ?,
                  version = version + 1 WHERE id = ?""", target, ContextHolder.require().actorId(), note,
                Sql.ts(clock.instant()), id);
        return jdbc.query("SELECT * FROM au_security_alert WHERE id = ?", (rs, i) -> view(rs), id).get(0);
    }

    private static Map<String, Object> view(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("rule_code", rs.getString("rule_code"));
        m.put("severity", rs.getString("severity"));
        m.put("subject", Sql.map(rs, "subject"));
        m.put("record_ids", Sql.strings(rs, "record_ids"));
        m.put("status", rs.getString("status"));
        m.put("handled_by", rs.getString("handled_by"));
        m.put("note", rs.getString("note"));
        m.put("created_at", Sql.iso(rs, "created_at"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        return m;
    }
}
