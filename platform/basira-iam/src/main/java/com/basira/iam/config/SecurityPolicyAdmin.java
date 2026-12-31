package com.basira.iam.config;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.event.EventPublisher;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 安全策略维护（安全管理员，{@code iam.policy:manage}）。每项策略整体替换，字段必须齐全，取值有上下限：
 * 下限按等保三级要求（定期改密、失败锁定、超时退出），上限防止误填。修改后立即生效（{@link SecurityPolicyStore} 每次读库）。
 * 管理员强制双因素是固定规则，不在这里配置。
 */
@Service
public class SecurityPolicyAdmin {

    /** 字段的允许范围（闭区间）。 */
    record Range(int min, int max) {
    }

    static final Map<String, Map<String, Range>> RULES = Map.of(
            "password", ordered("min_length", new Range(8, 64), "min_classes", new Range(2, 4),
                    "max_age_days", new Range(7, 365), "history", new Range(1, 24)),
            "lockout", ordered("max_failures", new Range(3, 10), "lock_minutes", new Range(5, 1440)),
            "session", ordered("idle_minutes", new Range(5, 120), "absolute_hours", new Range(1, 24),
                    "admin_max_sessions", new Range(1, 3), "user_max_sessions", new Range(1, 10)));

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final EventPublisher events;

    public SecurityPolicyAdmin(JdbcTemplate jdbc, ObjectMapper json, EventPublisher events) {
        this.jdbc = jdbc;
        this.json = json;
        this.events = events;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list() {
        return jdbc.query("SELECT key, value::text AS value, version, updated_by, updated_at FROM iam_security_policy ORDER BY key",
                (rs, i) -> row(rs.getString("key"), rs.getString("value"), rs.getInt("version"), rs.getString("updated_by"),
                        rs.getTimestamp("updated_at")));
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String key) {
        return list().stream().filter(p -> key.equals(p.get("key"))).findFirst()
                .orElseThrow(() -> new BasiraException(SdkErrors.NOT_FOUND));
    }

    /** {@code PUT /security-policies/{key}}：{@code {"expected_version": n, "value": {...}}}。 */
    @Transactional
    public Map<String, Object> update(BasiraContext actor, String key, Map<String, Object> body) {
        Map<String, Range> rules = RULES.get(key);
        Integer current = jdbc.queryForList("SELECT version FROM iam_security_policy WHERE key = ? FOR UPDATE", Integer.class, key)
                .stream().findFirst().orElse(null);
        if (rules == null || current == null) {
            throw new BasiraException(SdkErrors.NOT_FOUND);
        }
        if (!(body.get("expected_version") instanceof Number v)) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "expected_version"));
        }
        if (v.intValue() != current) {
            throw new BasiraException(SdkErrors.VERSION_CONFLICT, Map.of("current_version", current));
        }
        Map<String, Object> value = validate(key, body.get("value"));
        String text;
        try {
            text = json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        jdbc.update("UPDATE iam_security_policy SET value = ?::jsonb, updated_by = ?, updated_at = now(), version = version + 1 WHERE key = ?",
                text, actor.actorId(), key);
        events.publish("iam.events", key, "iam.security-policy.updated", Map.of("key", key, "value", value));
        return get(key);
    }

    /** 字段必须齐全、都是整数、在范围内；不认识的字段拒绝。 */
    static Map<String, Object> validate(String key, Object raw) {
        Map<String, Range> rules = RULES.get(key);
        if (!(raw instanceof Map<?, ?> in)) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "value"));
        }
        for (Object k : in.keySet()) {
            if (!rules.containsKey(String.valueOf(k))) {
                throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "value." + k));
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        rules.forEach((field, r) -> {
            Object x = in.get(field);
            if (!(x instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue())
                    || n.intValue() < r.min() || n.intValue() > r.max()) {
                throw new BasiraException(SdkErrors.VALIDATION, Msg.of("iam.policy.range", field, r.min(), r.max()),
                        Map.of("field", "value." + field, "min", r.min(), "max", r.max()));
            }
            out.put(field, n.intValue());
        });
        if ("session".equals(key) && (int) out.get("idle_minutes") > (int) out.get("absolute_hours") * 60) {
            throw new BasiraException(SdkErrors.VALIDATION, Msg.of("iam.policy.idle_over_absolute"), Map.of("field", "value.idle_minutes"));
        }
        return out;
    }

    private Map<String, Object> row(String key, String value, int version, String by, java.sql.Timestamp at) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("key", key);
        try {
            m.put("value", json.readValue(value, Map.class));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        m.put("version", version);
        m.put("updated_by", by);
        m.put("updated_at", at == null ? null : at.toInstant().toString());
        Map<String, Range> rules = RULES.get(key);
        if (rules != null) {
            Map<String, Object> limits = new LinkedHashMap<>();
            rules.forEach((f, r) -> limits.put(f, Map.of("min", r.min(), "max", r.max())));
            m.put("limits", limits);
        }
        return m;
    }

    private static Map<String, Range> ordered(Object... kv) {
        Map<String, Range> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], (Range) kv[i + 1]);
        }
        return m;
    }
}
