package com.basira.biz.ontology;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 已发布本体的只读视图：类型层级、强识别码、关系特性（消歧和融合时使用）。 */
public final class Ontology {

    public record Relation(String code, String inverseCode, boolean symmetric, Set<String> subjectTypes, Set<String> objectTypes,
                           boolean disabled) {
    }

    private final int version;
    private final Map<String, String> parents = new HashMap<>();
    private final Map<String, String> aliases = new HashMap<>();
    private final Set<String> types = new HashSet<>();
    private final Map<String, Set<String>> strongIds = new HashMap<>();
    private final Map<String, Relation> relations = new HashMap<>();
    /** 互逆关系的反向编码 → 正向关系 */
    private final Map<String, Relation> inverses = new HashMap<>();
    /** 手法标签编码（含停用的：规则集里引用停用的手法不算错，只是不会再出现）。 */
    private final Set<String> methodTags = new LinkedHashSet<>();

    @SuppressWarnings("unchecked")
    public Ontology(int version, Map<String, Object> content) {
        this.version = version;
        for (Map<String, Object> e : (List<Map<String, Object>>) content.getOrDefault("entity_types", List.of())) {
            String code = (String) e.get("code");
            types.add(code);
            if (e.get("parent") instanceof String p) {
                parents.put(code, p);
            }
            for (String a : (List<String>) e.getOrDefault("aliases", List.of())) {
                aliases.put(a.toLowerCase(), code);
            }
            Set<String> ids = new LinkedHashSet<>();
            for (Map<String, Object> p : (List<Map<String, Object>>) e.getOrDefault("properties", List.of())) {
                if (Boolean.TRUE.equals(p.get("strong_identifier"))) {
                    ids.add((String) p.get("code"));
                }
            }
            strongIds.put(code, ids);
        }
        for (Map<String, Object> r : (List<Map<String, Object>>) content.getOrDefault("relation_types", List.of())) {
            Relation rel = new Relation((String) r.get("code"), (String) r.get("inverse_code"), Boolean.TRUE.equals(r.get("symmetric")),
                    new LinkedHashSet<>((List<String>) r.getOrDefault("subject_types", List.of())),
                    new LinkedHashSet<>((List<String>) r.getOrDefault("object_types", List.of())),
                    Boolean.TRUE.equals(r.get("disabled")));
            relations.put(rel.code(), rel);
            if (rel.inverseCode() != null) {
                inverses.put(rel.inverseCode(), rel);
            }
        }
        for (Map<String, Object> t : (List<Map<String, Object>>) content.getOrDefault("method_tags", List.of())) {
            if (t.get("code") instanceof String c) {
                methodTags.add(c);
            }
        }
    }

    public Set<String> methodTags() {
        return java.util.Collections.unmodifiableSet(methodTags);
    }

    public int version() {
        return version;
    }

    public String normalizeType(String t) {
        if (t == null) {
            return null;
        }
        String s = t.toLowerCase();
        return types.contains(s) ? s : aliases.get(s);
    }

    /** 类型一致或互为上下级（2.4）。 */
    public boolean compatible(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return a.equals(b) || ancestors(a).contains(b) || ancestors(b).contains(a);
    }

    public Set<String> ancestors(String t) {
        Set<String> out = new LinkedHashSet<>();
        String p = parents.get(t);
        while (p != null && out.add(p)) {
            p = parents.get(p);
        }
        return out;
    }

    /** 该类型（含继承的）强识别码属性。 */
    public Set<String> strongIdentifiers(String type) {
        Set<String> out = new LinkedHashSet<>(strongIds.getOrDefault(type, Set.of()));
        for (String a : ancestors(type)) {
            out.addAll(strongIds.getOrDefault(a, Set.of()));
        }
        return out;
    }

    /**
     * 关系的存储方向：互逆关系的反向编码换成正向编码并交换主客体。
     * @return [编码, 是否交换]；不认识的编码返回 null
     */
    public Object[] forward(String code) {
        if (relations.containsKey(code)) {
            return new Object[] {code, false};
        }
        Relation r = inverses.get(code);
        return r == null ? null : new Object[] {r.code(), true};
    }

    public boolean symmetric(String code) {
        Relation r = relations.get(code);
        return r != null && r.symmetric();
    }

    /** type 是 ancestor 本身或其子类型。 */
    public boolean isA(String type, String ancestor) {
        return type != null && (type.equals(ancestor) || ancestors(type).contains(ancestor));
    }

    /**
     * 正向编码的关系是否允许这对主客体类型（与数据服务的本体校验一致：子类型自动满足，对称关系两个方向任一符合即可，
     * 停用的关系不允许）。不认识的编码返回 false。
     */
    public boolean allows(String code, String subjectType, String objectType) {
        Relation r = relations.get(code);
        if (r == null || r.disabled()) {
            return false;
        }
        return fits(r, subjectType, objectType) || (r.symmetric() && fits(r, objectType, subjectType));
    }

    private boolean fits(Relation r, String s, String o) {
        boolean okS = r.subjectTypes().isEmpty() || r.subjectTypes().stream().anyMatch(x -> isA(s, x));
        boolean okO = r.objectTypes().isEmpty() || r.objectTypes().stream().anyMatch(x -> isA(o, x));
        return okS && okO;
    }
}
