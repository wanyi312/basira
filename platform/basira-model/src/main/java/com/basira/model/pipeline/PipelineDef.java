package com.basira.model.pipeline;

import com.basira.model.capability.Capabilities;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 流水线定义（3.1）：{@code {"steps": [{"id", "capability", "depends_on", "optional", "when", "params"}]}}。
 * 解析时校验：步骤 ID 唯一、能力已知、依赖存在且无环、条件只用白名单字段和运算符。
 * 每条流水线末尾自动追加写入机器层的步骤 {@code store}（依赖全部步骤）。
 */
public record PipelineDef(List<Step> steps) {

    public static final String STORE_STEP = "store";
    private static final Pattern STEP_ID = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    /** 条件：字段 ==/!= '值'，多个条件用 && 连接。 */
    private static final Pattern CONDITION = Pattern.compile("\\s*(language|source_type|classification|org_type)\\s*(==|!=)\\s*'([A-Za-z0-9_.-]{0,32})'\\s*");
    public static final int MAX_STEPS = 20;

    public record Step(String id, String capability, List<String> dependsOn, boolean optional, String when,
                       Map<String, Object> params) {
    }

    @SuppressWarnings("unchecked")
    public static PipelineDef parse(Map<String, Object> def) {
        if (!(def.get("steps") instanceof List<?> raw) || raw.isEmpty() || raw.size() > MAX_STEPS) {
            throw new IllegalArgumentException("steps must be a non-empty list of at most " + MAX_STEPS);
        }
        List<Step> steps = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (Object o : raw) {
            if (!(o instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException("step must be an object");
            }
            String id = m.get("id") instanceof String s ? s : null;
            String cap = m.get("capability") instanceof String s ? s : null;
            if (id == null || !STEP_ID.matcher(id).matches() || STORE_STEP.equals(id) || !ids.add(id)) {
                throw new IllegalArgumentException("bad or duplicate step id: " + id);
            }
            if (cap == null || !Capabilities.PIPELINE.contains(cap)) {
                throw new IllegalArgumentException("unknown capability: " + cap);
            }
            List<String> deps = new ArrayList<>();
            if (m.get("depends_on") instanceof List<?> l) {
                for (Object d : l) {
                    deps.add(String.valueOf(d));
                }
            } else if (m.get("depends_on") != null) {
                throw new IllegalArgumentException("depends_on must be a list");
            }
            String when = m.get("when") instanceof String w && !w.isBlank() ? w.strip() : null;
            if (when != null) {
                conditions(when); // 校验
            }
            Map<String, Object> params = m.get("params") instanceof Map<?, ?> pm ? (Map<String, Object>) pm : Map.of();
            steps.add(new Step(id, cap, List.copyOf(deps), Boolean.TRUE.equals(m.get("optional")), when, Map.copyOf(params)));
        }
        for (Step s : steps) {
            for (String d : s.dependsOn()) {
                if (!ids.contains(d) || d.equals(s.id())) {
                    throw new IllegalArgumentException("step " + s.id() + " depends on unknown step " + d);
                }
            }
        }
        checkAcyclic(steps);
        return new PipelineDef(List.copyOf(steps));
    }

    /** 加上末尾的写入步骤。 */
    public List<Step> withStore() {
        List<Step> all = new ArrayList<>(steps);
        all.add(new Step(STORE_STEP, "data.store", steps.stream().map(Step::id).toList(), false, null, Map.of()));
        return all;
    }

    public Map<String, Object> toMap() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Step s : steps) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("capability", s.capability());
            if (!s.dependsOn().isEmpty()) {
                m.put("depends_on", s.dependsOn());
            }
            if (s.optional()) {
                m.put("optional", true);
            }
            if (s.when() != null) {
                m.put("when", s.when());
            }
            if (!s.params().isEmpty()) {
                m.put("params", s.params());
            }
            out.add(m);
        }
        return Map.of("steps", out);
    }

    private static void checkAcyclic(List<Step> steps) {
        Map<String, List<String>> deps = new HashMap<>();
        steps.forEach(s -> deps.put(s.id(), s.dependsOn()));
        Set<String> done = new HashSet<>();
        for (Step s : steps) {
            visit(s.id(), deps, new HashSet<>(), done);
        }
    }

    private static void visit(String id, Map<String, List<String>> deps, Set<String> path, Set<String> done) {
        if (done.contains(id)) {
            return;
        }
        if (!path.add(id)) {
            throw new IllegalArgumentException("cyclic dependency at " + id);
        }
        for (String d : deps.get(id)) {
            visit(d, deps, path, done);
        }
        path.remove(id);
        done.add(id);
    }

    private record Condition(String field, boolean equals, String value) {
    }

    private static List<Condition> conditions(String when) {
        List<Condition> out = new ArrayList<>();
        for (String part : when.split("&&", -1)) {
            Matcher m = CONDITION.matcher(part);
            if (!m.matches()) {
                throw new IllegalArgumentException("unsupported condition: " + part.strip());
            }
            out.add(new Condition(m.group(1), "==".equals(m.group(2)), m.group(3)));
        }
        return out;
    }

    /** 求值条件；字段值为空时按空字符串比较。 */
    public static boolean evaluate(String when, Map<String, String> facts) {
        if (when == null) {
            return true;
        }
        for (Condition c : conditions(when)) {
            String v = facts.getOrDefault(c.field(), "");
            boolean eq = c.value().equals(v == null ? "" : v);
            if (eq != c.equals()) {
                return false;
            }
        }
        return true;
    }
}
