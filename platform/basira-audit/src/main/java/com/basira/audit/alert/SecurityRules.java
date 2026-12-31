package com.basira.audit.alert;

import com.basira.audit.chain.AuditRecord;
import com.basira.audit.config.AuditProperties;
import com.basira.audit.support.Sql;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 内置安全告警规则（第 6 章），在写入事务中对每条新记录执行。跨时间窗口的计数直接查审计记录表
 * （按操作、操作人、地址建了索引），窗口以记录的发生时间为准。
 */
public class SecurityRules {

    public static final String LOGIN = "iam.auth.login";
    private static final List<String> PLATFORM_ADMINS = List.of("SYS_ADMIN", "SEC_ADMIN", "SEC_AUDITOR");

    private final JdbcTemplate jdbc;
    private final AlertService alerts;
    private final RuleSettings settings;
    private final AuditProperties.Rules cfg;

    public SecurityRules(JdbcTemplate jdbc, AlertService alerts, RuleSettings settings, AuditProperties props) {
        this.jdbc = jdbc;
        this.alerts = alerts;
        this.settings = settings;
        this.cfg = props.getRules();
    }

    /** 平台三员类型：来自角色；登录事件不带角色时，按以前记录过的管理员身份确定。 */
    public String adminType(List<String> roles, String actorId) {
        for (String r : roles) {
            for (String t : PLATFORM_ADMINS) {
                if (r.equals("ROLE-" + t)) {
                    return t;
                }
            }
        }
        List<String> known = jdbc.query("SELECT admin_type FROM au_admin_actor WHERE actor_id = ?", (rs, i) -> rs.getString(1), actorId);
        return known.isEmpty() || !PLATFORM_ADMINS.contains(known.get(0)) ? null : known.get(0);
    }

    public void evaluate(AuditRecord r) {
        rememberAdmin(r);
        if (LOGIN.equals(r.action())) {
            if (!"SUCCESS".equals(r.outcome())) {
                loginFailures(r);
            } else {
                adminNewIp(r);
            }
        }
        if ("DENIED".equals(r.outcome())) {
            deniedBurst(r);
        }
        if ("SUCCESS".equals(r.outcome())) {
            offHours(r);
            bulkExport(r);
            if ("iam.delegation.entered".equals(r.action())) {
                settings.get("SEC-DELEGATION").ifPresent(s -> alerts.raise("SEC-DELEGATION", "info",
                        subject("actor_id", r.actorId(), "org_id", r.orgId(), "grant_id", r.delegationGrantId()),
                        "grant:" + r.delegationGrantId() + ":" + r.auditId(), List.of(r.auditId()), null));
            }
            if ("sdk.cross-org:access".equals(r.action())) {
                settings.get("SEC-CROSS-ORG").ifPresent(s -> alerts.raise("SEC-CROSS-ORG", "info",
                        subject("actor_id", r.actorId(), "service", r.service(), "method", r.objectId()),
                        "xorg:" + r.service() + ":" + r.objectId(), List.of(r.auditId()), Duration.ofHours(1)));
            }
        }
    }

    private void rememberAdmin(AuditRecord r) {
        String type = r.actorAdminType();
        if (type == null && r.actorRoles().stream().anyMatch(x -> x.endsWith(":ORG_ADMIN"))) {
            type = "ORG_ADMIN";
        }
        if (type != null) {
            jdbc.update("""
                    INSERT INTO au_admin_actor (actor_id, admin_type, first_seen) VALUES (?, ?, ?) ON CONFLICT (actor_id) DO NOTHING""",
                    r.actorId(), type, Sql.ts(r.receivedAt()));
        }
    }

    private void loginFailures(AuditRecord r) {
        settings.get("SEC-LOGIN-FAIL").ifPresent(s -> {
            Duration w = Duration.ofMinutes(s.windowMinutes());
            if (r.objectId() != null) {
                List<String> ids = recent("action = ? AND outcome <> 'SUCCESS' AND object_id = ?", r, w, LOGIN, r.objectId());
                if (ids.size() >= s.threshold()) {
                    alerts.raise("SEC-LOGIN-FAIL", "medium", subject("account", r.objectId(), "count", ids.size()),
                            "acct:" + r.objectId(), ids, w);
                }
            }
            if (r.clientIp() != null) {
                List<String> ids = recent("action = ? AND outcome <> 'SUCCESS' AND client_ip = ?", r, w, LOGIN, r.clientIp());
                if (ids.size() >= s.threshold()) {
                    alerts.raise("SEC-LOGIN-FAIL", "medium", subject("ip", r.clientIp(), "count", ids.size()),
                            "ip:" + r.clientIp(), ids, w);
                }
            }
        });
        settings.get("SEC-LOGIN-SPRAY").ifPresent(s -> {
            if (r.clientIp() == null) {
                return;
            }
            Duration w = Duration.ofMinutes(s.windowMinutes());
            Integer accounts = jdbc.queryForObject("""
                    SELECT count(DISTINCT object_id) FROM au_record WHERE action = ? AND outcome <> 'SUCCESS' AND client_ip = ?
                      AND occurred_at > ? AND occurred_at <= ?""", Integer.class, LOGIN, r.clientIp(),
                    Sql.ts(r.occurredAt().minus(w)), Sql.ts(r.occurredAt()));
            if (accounts != null && accounts >= s.threshold()) {
                alerts.raise("SEC-LOGIN-SPRAY", "high", subject("ip", r.clientIp(), "accounts", accounts),
                        "ip:" + r.clientIp(), List.of(r.auditId()), w);
            }
        });
    }

    private void adminNewIp(AuditRecord r) {
        if (r.clientIp() == null) {
            return;
        }
        List<String> admin = jdbc.query("SELECT admin_type FROM au_admin_actor WHERE actor_id = ?", (rs, i) -> rs.getString(1),
                r.actorId());
        if (admin.isEmpty()) {
            return;
        }
        Integer known = jdbc.queryForObject("SELECT count(*) FROM au_actor_ip WHERE actor_id = ?", Integer.class, r.actorId());
        int inserted = jdbc.update("""
                INSERT INTO au_actor_ip (actor_id, client_ip, first_seen) VALUES (?, ?, ?) ON CONFLICT DO NOTHING""",
                r.actorId(), r.clientIp(), Sql.ts(r.receivedAt()));
        // 第一次登录不告警（没有可比较的历史地址）
        if (inserted > 0 && known != null && known > 0) {
            settings.get("SEC-ADMIN-NEW-IP").ifPresent(s -> alerts.raise("SEC-ADMIN-NEW-IP", "medium",
                    subject("actor_id", r.actorId(), "admin_type", admin.get(0), "ip", r.clientIp()),
                    "admin:" + r.actorId() + ":" + r.clientIp(), List.of(r.auditId()), null));
        }
    }

    private void deniedBurst(AuditRecord r) {
        settings.get("SEC-DENIED-BURST").ifPresent(s -> {
            Duration w = Duration.ofMinutes(s.windowMinutes());
            List<String> ids = recent("actor_id = ? AND outcome = 'DENIED'", r, w, r.actorId());
            if (ids.size() >= s.threshold()) {
                alerts.raise("SEC-DENIED-BURST", "medium", subject("actor_id", r.actorId(), "count", ids.size()),
                        "actor:" + r.actorId(), ids, w);
            }
        });
    }

    private void offHours(AuditRecord r) {
        if (cfg.getOffHoursActions().stream().noneMatch(p -> r.action().startsWith(p))) {
            return;
        }
        ZonedDateTime t = r.occurredAt().atZone(ZoneId.of(cfg.getZone()));
        DayOfWeek d = t.getDayOfWeek();
        boolean work = cfg.getWorkDays().contains(d.name()) && t.getHour() >= cfg.getWorkStartHour()
                && t.getHour() < cfg.getWorkEndHour();
        if (!work) {
            settings.get("SEC-OFF-HOURS").ifPresent(s -> alerts.raise("SEC-OFF-HOURS", "medium",
                    subject("actor_id", r.actorId(), "action", r.action(), "local_time", t.toLocalDateTime().toString()),
                    "actor:" + r.actorId(), List.of(r.auditId()), Duration.ofHours(1)));
        }
    }

    private void bulkExport(AuditRecord r) {
        if (!r.action().endsWith(":export") && !r.action().contains(":export-")) {
            return;
        }
        settings.get("SEC-BULK-EXPORT").ifPresent(s -> {
            Duration w = Duration.ofMinutes(s.windowMinutes());
            List<String> ids = recent("actor_id = ? AND outcome = 'SUCCESS' AND (action LIKE '%:export' OR action LIKE '%:export-%')",
                    r, w, r.actorId());
            if (ids.size() > s.threshold()) {
                alerts.raise("SEC-BULK-EXPORT", "high", subject("actor_id", r.actorId(), "count", ids.size()),
                        "actor:" + r.actorId(), ids, w);
            }
        });
    }

    private List<String> recent(String where, AuditRecord r, Duration window, Object... args) {
        Object[] all = new Object[args.length + 2];
        System.arraycopy(args, 0, all, 0, args.length);
        all[args.length] = Sql.ts(r.occurredAt().minus(window));
        all[args.length + 1] = Sql.ts(r.occurredAt());
        return jdbc.query("SELECT audit_id FROM au_record WHERE " + where + " AND occurred_at > ? AND occurred_at <= ? "
                + "ORDER BY occurred_at DESC LIMIT 1000", (rs, i) -> rs.getString(1), all);
    }

    private static Map<String, Object> subject(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            if (kv[i + 1] != null) {
                m.put((String) kv[i], kv[i + 1]);
            }
        }
        return m;
    }
}
