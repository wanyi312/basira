package com.basira.audit.query;

import com.basira.audit.domain.AuditErrors;
import com.basira.audit.support.Sql;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 检索条件（4.2）：时间范围必填；其他条件可选，精确匹配（操作 {@code action} 以 * 结尾时按前缀匹配）。 */
public record Criteria(Instant from, Instant to, Map<String, String> filters) {

    private static final Set<String> FIELDS = Set.of("actor_id", "actor_org_id", "actor_admin_type", "org_id", "service",
            "action", "object_type", "object_id", "outcome", "level", "trace_id", "client_ip", "delegation_grant_id");

    public static Criteria parse(Map<String, Object> body, Duration maxRange) {
        Instant from = time(body, "from");
        Instant to = time(body, "to");
        if (!to.isAfter(from)) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", "to"));
        }
        if (Duration.between(from, to).compareTo(maxRange) > 0) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.range", maxRange.toDays()));
        }
        Map<String, String> f = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : body.entrySet()) {
            if (FIELDS.contains(e.getKey()) && e.getValue() instanceof String s && !s.isBlank()) {
                if (s.length() > 128) {
                    throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", e.getKey()));
                }
                f.put(e.getKey(), s);
            }
        }
        return new Criteria(from, to, f);
    }

    private static Instant time(Map<String, Object> body, String k) {
        try {
            return Instant.parse(String.valueOf(body.get(k)));
        } catch (Exception e) {
            throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", k));
        }
    }

    public String sql(List<Object> args) {
        StringBuilder sb = new StringBuilder("occurred_at >= ? AND occurred_at < ?");
        args.add(Sql.ts(from));
        args.add(Sql.ts(to));
        filters.forEach((k, v) -> {
            if (k.equals("action") && v.endsWith("*")) {
                sb.append(" AND action LIKE ? ESCAPE '\\'");
                args.add(Sql.likeEscape(v.substring(0, v.length() - 1)) + "%");
            } else {
                sb.append(" AND ").append(k).append(" = ?");
                args.add(v);
            }
        });
        return sb.toString();
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("from", from.toString());
        m.put("to", to.toString());
        m.putAll(filters);
        return m;
    }

    /** 分页游标：上一页最后一条的 (occurred_at, chain_id, seq)。 */
    public record Cursor(Instant occurredAt, int chainId, long seq) {

        public String encode() {
            return Base64.getUrlEncoder().withoutPadding()
                    .encodeToString((occurredAt + "|" + chainId + "|" + seq).getBytes(StandardCharsets.UTF_8));
        }

        public static Cursor decode(String s) {
            try {
                String[] p = new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8).split("\\|");
                return new Cursor(Instant.parse(p[0]), Integer.parseInt(p[1]), Long.parseLong(p[2]));
            } catch (Exception e) {
                throw new BasiraException(AuditErrors.BAD_REQUEST, Msg.of("audit.field", "cursor"));
            }
        }
    }
}
