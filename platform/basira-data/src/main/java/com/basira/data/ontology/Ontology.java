package com.basira.data.ontology;

import com.basira.data.domain.DataErrors;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * 一个版本的本体（由业务服务维护，格式见《数据知识服务详细设计》10.3）。只做三件事：写入校验、按类型层级展开、
 * 对称和互逆关系的规范化（《业务服务详细设计》8.1）。
 */
public final class Ontology {

    public record Property(String code, String dataType, boolean multi, boolean strongIdentifier, List<String> enumValues,
                           Pattern pattern) {
    }

    public record EntityType(String code, String parent, boolean isAbstract, boolean disabled, Map<String, Property> ownProperties) {
    }

    public record RelationType(String code, String inverseCode, Set<String> subjectTypes, Set<String> objectTypes,
                               boolean symmetric, boolean temporal, boolean disabled) {
    }

    /** 规范化后的关系：类型编码（正向）和是否需要交换主客体。 */
    public record RelationRef(RelationType type, boolean swap) {
    }

    private final int version;
    private final Map<String, EntityType> entities = new LinkedHashMap<>();
    private final Map<String, String> entityAliases = new HashMap<>();
    private final Map<String, RelationType> relations = new LinkedHashMap<>();
    private final Map<String, String> inverses = new HashMap<>();

    @SuppressWarnings("unchecked")
    public static Ontology parse(Map<String, Object> body) {
        Object v = body.get("version");
        if (!(v instanceof Number n) || n.intValue() < 1) {
            throw new IllegalArgumentException("Ontology without version");
        }
        Ontology o = new Ontology(n.intValue());
        for (Map<String, Object> e : (List<Map<String, Object>>) body.getOrDefault("entity_types", List.of())) {
            Map<String, Property> props = new LinkedHashMap<>();
            for (Map<String, Object> p : (List<Map<String, Object>>) e.getOrDefault("properties", List.of())) {
                String pattern = (String) p.get("pattern");
                Pattern compiled;
                try {
                    compiled = pattern == null || pattern.isBlank() ? null : Pattern.compile(pattern);
                } catch (PatternSyntaxException ex) {
                    throw new IllegalArgumentException("Bad pattern for property " + p.get("code"), ex);
                }
                props.put((String) p.get("code"), new Property((String) p.get("code"),
                        String.valueOf(p.getOrDefault("data_type", "TEXT")), Boolean.TRUE.equals(p.get("multi")),
                        Boolean.TRUE.equals(p.get("strong_identifier")),
                        (List<String>) p.getOrDefault("enum_values", List.of()), compiled));
            }
            String code = (String) e.get("code");
            o.entities.put(code, new EntityType(code, (String) e.get("parent"), Boolean.TRUE.equals(e.get("abstract")),
                    Boolean.TRUE.equals(e.get("disabled")), props));
            for (String alias : (List<String>) e.getOrDefault("aliases", List.of())) {
                o.entityAliases.put(alias, code);
            }
        }
        for (Map<String, Object> r : (List<Map<String, Object>>) body.getOrDefault("relation_types", List.of())) {
            String code = (String) r.get("code");
            String inverse = (String) r.get("inverse_code");
            o.relations.put(code, new RelationType(code, inverse,
                    new LinkedHashSet<>((List<String>) r.getOrDefault("subject_types", List.of())),
                    new LinkedHashSet<>((List<String>) r.getOrDefault("object_types", List.of())),
                    Boolean.TRUE.equals(r.get("symmetric")), Boolean.TRUE.equals(r.get("temporal")),
                    Boolean.TRUE.equals(r.get("disabled"))));
            if (inverse != null && !inverse.isBlank()) {
                o.inverses.put(inverse, code);
            }
        }
        // 父类型必须存在且不成环
        for (EntityType t : o.entities.values()) {
            Set<String> seen = new LinkedHashSet<>();
            String cur = t.code();
            while (cur != null) {
                if (!seen.add(cur) || !o.entities.containsKey(cur)) {
                    throw new IllegalArgumentException("Bad entity type hierarchy at " + t.code());
                }
                cur = o.entities.get(cur).parent();
            }
        }
        return o;
    }

    private Ontology(int version) {
        this.version = version;
    }

    public int version() {
        return version;
    }

    /** 写入用的实体类型：存在、未停用、不是抽象类型。别名归一到正式编码。 */
    public String entityTypeForWrite(String code) {
        String c = entityAliases.getOrDefault(code, code);
        EntityType t = entities.get(c);
        if (t == null) {
            throw violation("data.ontology.entity_type", code);
        }
        if (t.disabled() || t.isAbstract()) {
            throw violation("data.ontology.entity_type_unusable", code);
        }
        return c;
    }

    public boolean isA(String type, String ancestor) {
        String cur = type;
        int guard = 0;
        while (cur != null && guard++ < 64) {
            if (cur.equals(ancestor)) {
                return true;
            }
            EntityType t = entities.get(cur);
            cur = t == null ? null : t.parent();
        }
        return false;
    }

    /** 查询时按类型层级展开：类型本身及全部子类型。 */
    public Set<String> withDescendants(String code) {
        String c = entityAliases.getOrDefault(code, code);
        Set<String> out = new LinkedHashSet<>();
        for (EntityType t : entities.values()) {
            if (isA(t.code(), c)) {
                out.add(t.code());
            }
        }
        if (out.isEmpty()) {
            out.add(c);
        }
        return out;
    }

    /** 该类型可用的全部属性（含继承）。 */
    public Map<String, Property> properties(String type) {
        List<EntityType> chain = new ArrayList<>();
        String cur = type;
        while (cur != null && entities.containsKey(cur)) {
            chain.add(0, entities.get(cur));
            cur = entities.get(cur).parent();
        }
        Map<String, Property> out = new LinkedHashMap<>();
        chain.forEach(t -> out.putAll(t.ownProperties()));
        return out;
    }

    /** 校验属性：必须是该类型定义过的属性，数据类型、枚举值、是否多值、格式都要符合。 */
    public void checkProperties(String type, Map<String, Object> values) {
        Map<String, Property> defs = properties(type);
        for (var e : values.entrySet()) {
            Property p = defs.get(e.getKey());
            if (p == null) {
                throw violation("data.ontology.property", e.getKey());
            }
            Object v = e.getValue();
            if (v == null) {
                continue;
            }
            if (v instanceof List<?> list) {
                if (!p.multi()) {
                    throw violation("data.ontology.property_single", e.getKey());
                }
                for (Object x : list) {
                    checkValue(p, x);
                }
            } else {
                checkValue(p, v);
            }
        }
    }

    /** 识别码只能是该类型的强识别码属性，格式要符合。 */
    public void checkIdentifiers(String type, Map<String, String> identifiers) {
        Map<String, Property> defs = properties(type);
        for (var e : identifiers.entrySet()) {
            Property p = defs.get(e.getKey());
            if (p == null || !p.strongIdentifier()) {
                throw violation("data.ontology.identifier", e.getKey());
            }
            checkValue(p, e.getValue());
        }
    }

    private void checkValue(Property p, Object v) {
        boolean ok = switch (p.dataType()) {
            case "NUMBER" -> v instanceof Number;
            case "DATE" -> v instanceof String s && parsesAsDate(s);
            case "ENUM" -> v instanceof String s && p.enumValues().contains(s);
            case "COORD" -> v instanceof Map<?, ?> m && m.get("lat") instanceof Number lat && m.get("lng") instanceof Number lng
                    && Math.abs(lat.doubleValue()) <= 90 && Math.abs(lng.doubleValue()) <= 180;
            default -> v instanceof String s && !s.isBlank() && s.length() <= 2000;
        };
        if (ok && p.pattern() != null) {
            ok = p.pattern().matcher(v.toString()).matches();
        }
        if (!ok) {
            throw violation("data.ontology.value", p.code());
        }
    }

    private static boolean parsesAsDate(String s) {
        try {
            if (s.length() == 10) {
                LocalDate.parse(s);
            } else {
                Instant.parse(s);
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * 关系类型：存在、未停用；用互逆编码写入时换成正向编码并交换主客体；主客体类型符合约束（子类型自动满足）。
     */
    public RelationRef relation(String code, String subjectType, String objectType) {
        boolean swap = false;
        String c = code;
        if (!relations.containsKey(c) && inverses.containsKey(c)) {
            c = inverses.get(c);
            swap = true;
        }
        RelationType t = relations.get(c);
        if (t == null || t.disabled()) {
            throw violation("data.ontology.relation_type", code);
        }
        String s = swap ? objectType : subjectType;
        String o = swap ? subjectType : objectType;
        boolean okS = t.subjectTypes().isEmpty() || t.subjectTypes().stream().anyMatch(x -> isA(s, x));
        boolean okO = t.objectTypes().isEmpty() || t.objectTypes().stream().anyMatch(x -> isA(o, x));
        if (t.symmetric() && !(okS && okO)) {
            // 对称关系：两个方向任一符合即可
            okS = t.subjectTypes().stream().anyMatch(x -> isA(o, x)) || t.subjectTypes().isEmpty();
            okO = t.objectTypes().stream().anyMatch(x -> isA(s, x)) || t.objectTypes().isEmpty();
        }
        if (!okS || !okO) {
            throw violation("data.ontology.relation_endpoints", code + "(" + subjectType + ", " + objectType + ")");
        }
        return new RelationRef(t, swap);
    }

    private static BasiraException violation(String key, Object arg) {
        return new BasiraException(DataErrors.ONTOLOGY_VIOLATION, Msg.of(key, arg));
    }
}
