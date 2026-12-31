package com.basira.model.ontology;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型引擎用到的本体部分：可由模型抽取的实体类型、关系类型（含互逆编码），以及给模型的说明。
 * 完整的写入校验在数据/知识服务（《数据知识服务详细设计》3.8）；这里只用于生成提示词和丢弃不在本体中的类型。
 */
public final class OntologyView {

    private final int version;
    private final Map<String, String> entityTypes = new LinkedHashMap<>();   // 编码 → 说明
    private final Map<String, String> entityAliases = new LinkedHashMap<>();
    private final Map<String, String> relationTypes = new LinkedHashMap<>(); // 编码（含互逆编码）→ 说明
    private final Map<String, String> parents = new LinkedHashMap<>();       // 实体类型 → 上级类型（含抽象类型）
    /** 关系编码（含互逆编码，已换成该编码自己的方向）→ 主客体类型约束 */
    private final Map<String, Endpoints> endpoints = new LinkedHashMap<>();
    /** 实体类型 → 自身定义的可抽取属性（不含强识别码，识别码另行抽取）：编码 → 定义 */
    private final Map<String, Map<String, PropertyDef>> ownProperties = new LinkedHashMap<>();
    /** 各类型自己定义的强识别码（编码 → 说明），抽取提示里列出，模型才知道该填哪些。 */
    private final Map<String, Map<String, String>> ownIdentifiers = new LinkedHashMap<>();
    /** 手法标签（doc/航迹参与交叉印证设计.md 3.2）：编码 → 说明（description，没有时取英文名称） */
    private final Map<String, String> methodTags = new LinkedHashMap<>();

    /**
     * 可由模型抽取的属性（评审 R5-P04）：数据类型、枚举值和格式（pattern）用于丢弃明显不合格的值，完整校验在数据/知识服务。
     * {@code hint} 取属性的 description，写进提示词（例如船旗要求两位国家代码）。
     */
    public record PropertyDef(String code, String dataType, List<String> enumValues, java.util.regex.Pattern pattern, String hint) {
        public PropertyDef(String code, String dataType, List<String> enumValues) {
            this(code, dataType, enumValues, null, null);
        }
    }

    /** 主客体类型约束；集合为空表示不限。对称关系两个方向任一符合即可。 */
    public record Endpoints(Set<String> subjects, Set<String> objects, boolean symmetric) {
    }

    @SuppressWarnings("unchecked")
    public static OntologyView parse(Map<String, Object> body) {
        if (!(body.get("version") instanceof Number n) || n.intValue() < 1) {
            throw new IllegalArgumentException("Ontology without version");
        }
        OntologyView o = new OntologyView(n.intValue());
        for (Map<String, Object> e : (List<Map<String, Object>>) body.getOrDefault("entity_types", List.of())) {
            boolean usable = !Boolean.TRUE.equals(e.get("abstract")) && !Boolean.TRUE.equals(e.get("disabled"))
                    && !Boolean.FALSE.equals(e.get("extractable"));
            String code = (String) e.get("code");
            if (e.get("parent") instanceof String parent) {
                o.parents.put(code, parent);
            }
            Map<String, PropertyDef> props = new LinkedHashMap<>();
            for (Map<String, Object> p : (List<Map<String, Object>>) e.getOrDefault("properties", List.of())) {
                if (!Boolean.TRUE.equals(p.get("strong_identifier")) && !Boolean.TRUE.equals(p.get("multi")) && p.get("code") instanceof String pc) {
                    java.util.regex.Pattern pat = null;
                    if (p.get("pattern") instanceof String ps && !ps.isBlank()) {
                        try {
                            pat = java.util.regex.Pattern.compile(ps);
                        } catch (RuntimeException ignored) {
                            // 业务服务发布前已校验；万一不合法，只是不在这里预筛
                        }
                    }
                    props.put(pc, new PropertyDef(pc, String.valueOf(p.getOrDefault("data_type", "TEXT")),
                            (List<String>) p.getOrDefault("enum_values", List.of()), pat,
                            p.get("description") instanceof String h && !h.isBlank() ? h.strip() : null));
                }
            }
            o.ownProperties.put(code, props);
            Map<String, String> ids = new LinkedHashMap<>();
            for (Map<String, Object> p : (List<Map<String, Object>>) e.getOrDefault("properties", List.of())) {
                if (Boolean.TRUE.equals(p.get("strong_identifier")) && p.get("code") instanceof String pc) {
                    ids.put(pc, p.get("description") instanceof String h && !h.isBlank() ? h.strip() : "");
                }
            }
            o.ownIdentifiers.put(code, ids);
            if (usable) {
                o.entityTypes.put(code, describe(e));
                for (String a : (List<String>) e.getOrDefault("aliases", List.of())) {
                    o.entityAliases.put(a, code);
                }
            }
        }
        for (Map<String, Object> r : (List<Map<String, Object>>) body.getOrDefault("relation_types", List.of())) {
            if (Boolean.TRUE.equals(r.get("disabled"))) {
                continue;
            }
            Set<String> subjects = new LinkedHashSet<>((List<String>) r.getOrDefault("subject_types", List.of()));
            Set<String> objects = new LinkedHashSet<>((List<String>) r.getOrDefault("object_types", List.of()));
            boolean symmetric = Boolean.TRUE.equals(r.get("symmetric"));
            o.relationTypes.put((String) r.get("code"), describe(r));
            o.endpoints.put((String) r.get("code"), new Endpoints(subjects, objects, symmetric));
            if (r.get("inverse_code") instanceof String inv && !inv.isBlank()) {
                o.relationTypes.put(inv, "inverse of " + r.get("code"));
                o.endpoints.put(inv, new Endpoints(objects, subjects, symmetric)); // 互逆编码：主客体对调
            }
        }
        for (Map<String, Object> t : (List<Map<String, Object>>) body.getOrDefault("method_tags", List.of())) {
            if (Boolean.TRUE.equals(t.get("disabled")) || !(t.get("code") instanceof String c)) {
                continue;
            }
            String d = describe(t);
            if (d.isEmpty() && t.get("names") instanceof Map<?, ?> names && names.get("en") != null) {
                d = names.get("en").toString();
            }
            o.methodTags.put(c, d);
        }
        return o;
    }

    public boolean methodTag(String code) {
        return code != null && methodTags.containsKey(code);
    }

    /** 提示词中的手法列表：{@code - transponder_off: ...}。没有手法时为空字符串。 */
    public String describeMethods() {
        StringBuilder b = new StringBuilder();
        methodTags.forEach((k, v) -> b.append("- ").append(k).append(v.isBlank() ? "" : ": " + v).append('\n'));
        return b.toString();
    }

    private static String describe(Map<String, Object> m) {
        Object d = m.get("description");
        if (d == null) {
            d = m.get("name_en");
        }
        return d == null ? "" : d.toString();
    }

    private OntologyView(int version) {
        this.version = version;
    }

    public int version() {
        return version;
    }

    /** 模型给出的实体类型归一到正式编码；不在本体中（或不可抽取）时返回 null。 */
    public String entityType(String code) {
        if (code == null) {
            return null;
        }
        String c = entityAliases.getOrDefault(code, code);
        return entityTypes.containsKey(c) ? c : null;
    }

    public boolean relationType(String code) {
        return code != null && relationTypes.containsKey(code);
    }

    public Set<String> entityCodes() {
        return entityTypes.keySet();
    }

    public Set<String> relationCodes() {
        return relationTypes.keySet();
    }

    /** 提示词中的类型说明，从本体自动生成（2.2）。 */
    public String describeEntities() {
        StringBuilder b = new StringBuilder();
        entityTypes.forEach((k, v) -> {
            b.append("- ").append(k).append(v.isBlank() ? "" : ": " + v);
            Map<String, PropertyDef> props = properties(k);
            if (!props.isEmpty()) {
                List<String> d = new ArrayList<>();
                props.values().forEach(p -> {
                    List<String> notes = new ArrayList<>();
                    if (p.hint() != null) {
                        notes.add(p.hint());
                    }
                    if ("ENUM".equals(p.dataType()) && !p.enumValues().isEmpty()) {
                        notes.add("one of " + String.join("|", p.enumValues().subList(0, Math.min(40, p.enumValues().size()))));
                    } else if ("NUMBER".equals(p.dataType())) {
                        notes.add("number");
                    } else if ("DATE".equals(p.dataType())) {
                        notes.add("YYYY-MM-DD");
                    } else if ("COORD".equals(p.dataType())) {
                        // 2026-12-30：原来写 "omit unless the source writes coordinates"，模型理解成没写坐标就不抽这个地点，地名召回只有 5/24
                        // 第二轮（召回 19/24 → ?）：类型列表里只留一句，写法要求放到提示词的 Properties 段
                        notes.add("only when the source writes coordinates");
                    }
                    d.add(p.code() + (notes.isEmpty() ? "" : " (" + String.join("; ", notes) + ")"));
                });
                b.append(" [properties: ").append(String.join(", ", d)).append(']');
            }
            Map<String, String> ids = identifiers(k);
            if (!ids.isEmpty()) {
                List<String> d = new ArrayList<>();
                ids.forEach((c, h) -> d.add(c + (h.isEmpty() ? "" : " (" + h + ")")));
                b.append(" [identifiers: ").append(String.join(", ", d)).append(']');
            }
            b.append('\n');
        });
        return b.toString();
    }

    /** 该类型可抽取的属性（含上级类型定义的）。 */
    /** 该类型的强识别码（含上级类型定义的），编码 → 说明。 */
    public Map<String, String> identifiers(String type) {
        List<String> chain = new ArrayList<>();
        for (String cur = type; cur != null && !chain.contains(cur); cur = parents.get(cur)) {
            chain.add(0, cur);
        }
        Map<String, String> out = new LinkedHashMap<>();
        chain.forEach(t -> out.putAll(ownIdentifiers.getOrDefault(t, Map.of())));
        return out;
    }

    public Map<String, PropertyDef> properties(String type) {
        List<String> chain = new ArrayList<>();
        for (String cur = type; cur != null && !chain.contains(cur); cur = parents.get(cur)) {
            chain.add(0, cur);
        }
        Map<String, PropertyDef> out = new LinkedHashMap<>();
        chain.forEach(t -> out.putAll(ownProperties.getOrDefault(t, Map.of())));
        return out;
    }

    /**
     * 关系类型说明，附主客体类型约束（抽象类型展开为可抽取的子类型），例如
     * {@code - member_of: member of [subject: person; object: organization]}。
     */
    public String describeRelations() {
        StringBuilder b = new StringBuilder();
        relationTypes.forEach((k, v) -> {
            b.append("- ").append(k).append(v.isBlank() ? "" : ": " + v);
            Endpoints e = endpoints.get(k);
            if (e != null && !(e.subjects().isEmpty() && e.objects().isEmpty())) {
                b.append(" [subject: ").append(typeList(e.subjects())).append("; object: ").append(typeList(e.objects()));
                b.append(e.symmetric() ? "; symmetric, either direction" : "").append(']');
            }
            b.append('\n');
        });
        return b.toString();
    }

    /** type 是 ancestor 本身或其子类型。 */
    public boolean isA(String type, String ancestor) {
        for (String t = type; t != null; t = parents.get(t)) {
            if (t.equals(ancestor)) {
                return true;
            }
        }
        return false;
    }

    /** 关系是否允许这对主客体类型（与数据服务的写入校验一致）。不认识的编码返回 false。 */
    public boolean allows(String code, String subjectType, String objectType) {
        Endpoints e = endpoints.get(code);
        if (e == null) {
            return false;
        }
        return fits(e, subjectType, objectType) || (e.symmetric() && fits(e, objectType, subjectType));
    }

    private boolean fits(Endpoints e, String s, String o) {
        return (e.subjects().isEmpty() || e.subjects().stream().anyMatch(x -> isA(s, x)))
                && (e.objects().isEmpty() || e.objects().stream().anyMatch(x -> isA(o, x)));
    }

    /** 约束中的类型展开为可抽取的类型（自身可抽取时保留自身，再加上可抽取的子类型）。 */
    private String typeList(Set<String> types) {
        if (types.isEmpty()) {
            return "any";
        }
        Set<String> out = new LinkedHashSet<>();
        for (String t : types) {
            for (String c : entityTypes.keySet()) {
                if (isA(c, t)) {
                    out.add(c);
                }
            }
        }
        return out.isEmpty() ? String.join(", ", types) : String.join(", ", new ArrayList<>(out));
    }
}
