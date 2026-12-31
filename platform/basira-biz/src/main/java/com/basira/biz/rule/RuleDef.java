package com.basira.biz.rule;

import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.watch.Area;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 告警规则定义（4.2）。每种规则类型可用的字段和运算符在这里声明（白名单），不接受任意表达式。
 * 多值字段（如素材中所有提及的实体类型）任一值满足即算满足。
 */
public record RuleDef(String type, String name, String severity, boolean matchAll, List<Condition> conditions,
                      int windowMinutes, int threshold, int suppressionMinutes, Integer slaMinutes, int riskWeight) {

    public record Condition(String field, String op, Object value, Double radiusKm, Pattern regex, Area area) {
    }

    private static final Set<String> SEVERITIES = Set.of("low", "medium", "high", "critical");
    private static final Set<String> TEXT_OPS = Set.of("eq", "ne", "in", "contains", "regex");
    private static final Set<String> ENUM_OPS = Set.of("eq", "ne", "in");
    private static final Set<String> NUM_OPS = Set.of("eq", "ne", "gt", "lt");
    private static final Set<String> GEO_OPS = Set.of("within_km", "within_polygon");
    private static final Set<String> BOOL_OPS = Set.of("eq");

    private static final Map<String, Map<String, Set<String>>> FIELDS = Map.of(
            "content", Map.of("text", TEXT_OPS, "language", ENUM_OPS, "source_type", ENUM_OPS, "entity_type", ENUM_OPS,
                    "identifier", ENUM_OPS, "relation_type", ENUM_OPS, "watchlist_hit", BOOL_OPS, "platform_count", NUM_OPS),
            "geofence", track(Map.of()),
            "track_anomaly", track(Map.of("gap_minutes", NUM_OPS, "climb_fpm", NUM_OPS, "heading_change_deg", NUM_OPS)),
            "corroboration", Map.of("strength", ENUM_OPS, "relation_type", ENUM_OPS, "weighted_score", NUM_OPS,
                    "watchlist_hit", BOOL_OPS),
            // 图谱变化（data.graph.changed）：change 为 entity_created / entity_updated / relation_created / relation_updated
            "graph_pattern", Map.of("change", ENUM_OPS, "relation_type", ENUM_OPS, "relation_state", ENUM_OPS, "tier", ENUM_OPS,
                    "entity_type", ENUM_OPS, "entity_id", ENUM_OPS, "label", TEXT_OPS, "watchlist_hit", BOOL_OPS));

    /** 布尔字段：值必须是 true / false。 */
    private static final Set<String> BOOL_FIELDS = Set.of("watchlist_hit", "country_mismatch", "callsign_changed", "address_invalid",
            "identity_mismatch");

    /** 地理围栏、航迹异常共用的航迹字段（含身份核对，doc/身份不符航迹规则设计.md），再加上各自的字段。 */
    private static Map<String, Set<String>> track(Map<String, Set<String>> extra) {
        Map<String, Set<String>> m = new java.util.HashMap<>(Map.of("position", GEO_OPS, "ground_speed_kt", NUM_OPS,
                "altitude_ft", NUM_OPS, "track_kind", ENUM_OPS, "category", ENUM_OPS, "callsign", TEXT_OPS, "squawk", ENUM_OPS));
        m.putAll(Map.of("reg_country", ENUM_OPS, "operator_country", ENUM_OPS, "country_mismatch", BOOL_OPS,
                "callsign_changed", BOOL_OPS, "address_invalid", BOOL_OPS, "identity_mismatch", BOOL_OPS));
        m.putAll(extra);
        return Map.copyOf(m);
    }

    public static boolean known(String type) {
        return FIELDS.containsKey(type);
    }

    public static RuleDef parse(String type, Map<String, Object> d) {
        Map<String, Set<String>> fields = FIELDS.get(type);
        if (fields == null) {
            throw Json.bad("type");
        }
        String severity = Json.text(d, "severity", 12, true);
        if (!SEVERITIES.contains(severity)) {
            throw Json.bad("severity");
        }
        String match = d.get("match") == null ? "all" : String.valueOf(d.get("match"));
        if (!match.equals("all") && !match.equals("any")) {
            throw Json.bad("match");
        }
        List<Map<String, Object>> raw = Json.maps(d.get("conditions"), "conditions");
        if (raw.isEmpty() || raw.size() > 20) {
            throw Json.bad("conditions");
        }
        List<Condition> conds = new ArrayList<>();
        for (Map<String, Object> c : raw) {
            String field = Json.text(c, "field", 32, true);
            String op = Json.text(c, "op", 16, true);
            Set<String> ops = fields.get(field);
            if (ops == null || !ops.contains(op)) {
                throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.rule.condition", field, op));
            }
            conds.add(condition(field, op, c));
        }
        // 风险权重（doc/风险分制设计.md）：只用于内容规则
        int weight = nz(Json.integer(d, "risk_weight", 0, 100, false), 0);
        if (weight > 0 && !type.equals("content")) {
            throw Json.bad("risk_weight");
        }
        return new RuleDef(type, Json.text(d, "name", 128, true), severity, match.equals("all"), conds,
                nz(Json.integer(d, "window_minutes", 1, 1440, false), 5), nz(Json.integer(d, "threshold", 1, 10_000, false), 1),
                nz(Json.integer(d, "suppression_minutes", 0, 10_080, false), 15), Json.integer(d, "sla_minutes", 1, 43_200, false),
                weight);
    }

    private static int nz(Integer v, int dflt) {
        return v == null ? dflt : v;
    }

    private static Condition condition(String field, String op, Map<String, Object> c) {
        Object v = c.get("value");
        switch (op) {
            case "regex" -> {
                if (!(v instanceof String s) || s.isEmpty() || s.length() > 200) {
                    throw Json.bad("conditions");
                }
                try {
                    return new Condition(field, op, s, null, Pattern.compile(s, Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE), null);
                } catch (RuntimeException e) {
                    throw Json.bad("conditions");
                }
            }
            case "within_km" -> {
                Double r = Json.number(c.get("radius_km"), "conditions");
                if (r == null || r <= 0 || r > 5000) {
                    throw Json.bad("conditions");
                }
                Area a = Area.parse(Map.of("center", v == null ? Map.of() : v, "radius_km", r), "conditions");
                return new Condition(field, op, v, r, null, a);
            }
            case "within_polygon" -> {
                return new Condition(field, op, v, null, null, Area.parse(Map.of("polygon", v == null ? List.of() : v), "conditions"));
            }
            case "in" -> {
                if (!(v instanceof List<?> l) || l.isEmpty() || l.size() > 200) {
                    throw Json.bad("conditions");
                }
                return new Condition(field, op, l.stream().map(x -> String.valueOf(x).toLowerCase()).toList(), null, null, null);
            }
            case "gt", "lt" -> {
                return new Condition(field, op, Json.number(v, "conditions"), null, null, null);
            }
            default -> {
                if (v == null || v instanceof Map || v instanceof List) {
                    throw Json.bad("conditions");
                }
                if (BOOL_FIELDS.contains(field) && !(v instanceof Boolean)) {
                    throw Json.bad("conditions");
                }
                return new Condition(field, op, v instanceof String s ? s.toLowerCase() : v, null, null, null);
            }
        }
    }

    /**
     * 判断事实是否满足规则条件。
     * @param facts 字段 → 值；多值字段为集合，位置为 {@code List<double[]{lat, lng}>}
     * @param regexBudgetMs 每个正则匹配的时间上限，超时视为不满足
     */
    public boolean matches(Map<String, Object> facts, int regexBudgetMs) {
        for (Condition c : conditions) {
            boolean ok = test(c, facts.get(c.field()), regexBudgetMs);
            if (matchAll && !ok) {
                return false;
            }
            if (!matchAll && ok) {
                return true;
            }
        }
        return matchAll;
    }

    /** 每个条件是否满足（风险分构成用），顺序与条件相同。 */
    public List<Boolean> checks(Map<String, Object> facts, int regexBudgetMs) {
        List<Boolean> out = new ArrayList<>();
        for (Condition c : conditions) {
            out.add(test(c, facts.get(c.field()), regexBudgetMs));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static boolean test(Condition c, Object fact, int budget) {
        if (fact == null) {
            return false;
        }
        if (c.field().equals("position")) {
            for (double[] p : (List<double[]>) fact) {
                if (c.area().contains(p[0], p[1])) {
                    return true;
                }
            }
            return false;
        }
        Collection<?> values = fact instanceof Collection<?> col ? col : List.of(fact);
        for (Object v : values) {
            if (v != null && one(c, v, budget)) {
                return true;
            }
        }
        return false;
    }

    private static boolean one(Condition c, Object v, int budget) {
        switch (c.op()) {
            case "gt", "lt" -> {
                if (!(v instanceof Number n)) {
                    return false;
                }
                double x = (Double) c.value();
                return c.op().equals("gt") ? n.doubleValue() > x : n.doubleValue() < x;
            }
            case "eq", "ne" -> {
                boolean eq;
                if (v instanceof Number n && c.value() instanceof Number x) {
                    eq = n.doubleValue() == x.doubleValue();
                } else {
                    eq = String.valueOf(v).toLowerCase().equals(String.valueOf(c.value()).toLowerCase());
                }
                return c.op().equals("eq") == eq;
            }
            case "in" -> {
                return ((List<?>) c.value()).contains(String.valueOf(v).toLowerCase());
            }
            case "contains" -> {
                return String.valueOf(v).toLowerCase().contains(String.valueOf(c.value()));
            }
            case "regex" -> {
                try {
                    return c.regex().matcher(new Deadline(String.valueOf(v), System.nanoTime() + budget * 1_000_000L)).find();
                } catch (Deadline.Timeout e) {
                    TIMED_OUT.set(Boolean.TRUE); // 按未命中处理，但要留记录（评审 Z58）
                    return false;
                }
            }
            default -> {
                return false;
            }
        }
    }

    public Map<String, Object> describe() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("severity", severity);
        m.put("conditions", conditions.size());
        return m;
    }

    private static final ThreadLocal<Boolean> TIMED_OUT = new ThreadLocal<>();

    /** 上一次 {@link #matches} 之后本线程是否发生过正则超时；读取后清除。 */
    public static boolean takeTimeout() {
        boolean t = Boolean.TRUE.equals(TIMED_OUT.get());
        TIMED_OUT.remove();
        return t;
    }

    /** 带截止时间的字符序列：正则回溯过多时在读取字符时中止（4.2 正则超时保护）。 */
    static final class Deadline implements CharSequence {
        static final class Timeout extends RuntimeException {
            Timeout() {
                super(null, null, false, false);
            }
        }

        private final CharSequence s;
        private final long deadline;
        private int reads;

        Deadline(CharSequence s, long deadline) {
            this.s = s;
            this.deadline = deadline;
        }

        @Override
        public char charAt(int index) {
            if ((++reads & 0x3FF) == 0 && System.nanoTime() > deadline) {
                throw new Timeout();
            }
            return s.charAt(index);
        }

        @Override
        public int length() {
            return s.length();
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            return new Deadline(s.subSequence(start, end), deadline);
        }

        @Override
        public String toString() {
            return s.toString();
        }
    }
}
