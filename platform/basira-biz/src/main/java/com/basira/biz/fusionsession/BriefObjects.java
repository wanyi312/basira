package com.basira.biz.fusionsession;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 送给 AI 研判的对象（doc/融合研判工作台与AI研判摘要设计.md 2.3）：钉选的对象和种子实体必须保留；其余关系先取与种子直接相连的，
 * 再按印证强度排序；实体取种子、钉选，再按关系顺序带上两端。实体最多 40 个、关系最多 60 条，合计最多 80 个。
 */
public final class BriefObjects {

    static final int MAX_ENTITIES = 40;
    static final int MAX_RELATIONS = 60;
    /** 模型引擎对合计数量的上限（设计 2.1）：关系先取，实体用剩下的名额。 */
    static final int MAX_OBJECTS = 80;
    private static final Map<String, Integer> RANK = Map.of("strong", 0, "mid", 1, "weak", 2);

    private BriefObjects() {
    }

    /** 选择结果：对象列表，以及因为上限没有送出的实体、关系个数。 */
    public record Picked(List<Map<String, Object>> objects, int droppedEntities, int droppedRelations) {
    }

    public static Picked pick(Set<String> seeds, List<Map<String, Object>> pinned, List<Map<String, Object>> edges,
                              Map<String, String> strength, Set<String> nodes) {
        Set<String> pinnedRelations = new LinkedHashSet<>();
        Set<String> pinnedEntities = new LinkedHashSet<>();
        for (Map<String, Object> p : pinned) {
            ("relation".equals(p.get("type")) ? pinnedRelations : pinnedEntities).add(String.valueOf(p.get("id")));
        }
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        edges.forEach(e -> byId.put(String.valueOf(e.get("id")), e));
        List<String> rest = new ArrayList<>(byId.keySet());
        rest.removeAll(pinnedRelations);
        rest.sort(Comparator.<String>comparingInt(id -> touches(byId.get(id), seeds) ? 0 : 1)
                .thenComparingInt(id -> strength.get(id) == null ? 3 : RANK.getOrDefault(strength.get(id), 3)));
        List<String> relations = new ArrayList<>(pinnedRelations);
        int droppedRelations = 0;
        for (String id : rest) {
            if (relations.size() < MAX_RELATIONS) {
                relations.add(id);
            } else {
                droppedRelations++;
            }
        }
        Set<String> entities = new LinkedHashSet<>();
        seeds.stream().filter(nodes::contains).forEach(entities::add);
        entities.addAll(pinnedEntities);
        for (String id : relations) {
            Map<String, Object> e = byId.get(id);
            if (e != null) {
                entities.add(String.valueOf(e.get("source_entity_id")));
                entities.add(String.valueOf(e.get("target_entity_id")));
            }
        }
        List<String> kept = entities.stream().limit(Math.min(MAX_ENTITIES, MAX_OBJECTS - relations.size())).toList();
        int droppedEntities = Math.max(0, nodes.size() - kept.size());
        List<Map<String, Object>> out = new ArrayList<>();
        for (String id : kept) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("type", "entity");
            o.put("id", id);
            o.put("focus", seeds.contains(id));
            o.put("pinned", pinnedEntities.contains(id));
            out.add(o);
        }
        for (String id : relations) {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("type", "relation");
            o.put("id", id);
            o.put("pinned", pinnedRelations.contains(id));
            out.add(o);
        }
        return new Picked(out, droppedEntities, droppedRelations);
    }

    private static boolean touches(Map<String, Object> e, Set<String> seeds) {
        return seeds.contains(String.valueOf(e.get("source_entity_id"))) || seeds.contains(String.valueOf(e.get("target_entity_id")));
    }
}
