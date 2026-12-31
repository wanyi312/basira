package com.basira.biz.corroboration;

import com.basira.biz.client.DataClient;
import com.basira.biz.outbound.Outbound;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/** 印证的异步任务：强度写回数据服务（strength）；规则集发布后重算（recorroborate）。 */
public final class CorroborationTasks {

    private static final Logger log = LoggerFactory.getLogger(CorroborationTasks.class);
    /** 强度写回的原因。只改了强度字段，带这个原因的 {@code data.graph.changed} 不再触发印证（否则每次写回都会再算一遍）。 */
    public static final String STRENGTH_REASON = "交叉印证强度更新";

    private CorroborationTasks() {
    }

    /** 关系的印证强度写回（{@code corroboration_strength}），带当前版本号；版本冲突时由队列重试。 */
    public static Outbound.Task strength(DataClient data) {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "strength";
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                String id = (String) p.get("relation_id");
                Map<String, Object> r = data.relation(id);
                if (p.get("strength").equals(r.get("corroboration_strength"))) {
                    return;
                }
                Map<String, Object> upd = new LinkedHashMap<>();
                upd.put("id", id);
                upd.put("expected_version", r.get("version"));
                upd.put("corroboration_strength", p.get("strength"));
                data.changes(Map.of("reason", STRENGTH_REASON, "relations", List.of(upd)), "strength:" + jobId + ":" + r.get("version"));
            }
        };
    }

    /** 一个实体最多重新印证的关系数（坐标、识别码变化时）。 */
    static final int MAX_ENTITY_RELATIONS = 50;

    public static Outbound.Task recorroborate(Corroborator corroborator, Outbound outbound, TransactionTemplate tx) {
        return recorroborate(corroborator, outbound, tx, null);
    }

    /** 重新印证：{@code relation_ids} 直接给出的关系，以及 {@code entity_ids} 中实体的关系（经数据服务子图查出，每个实体最多 50 条）。 */
    public static Outbound.Task recorroborate(Corroborator corroborator, Outbound outbound, TransactionTemplate tx, DataClient data) {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "recorroborate";
            }

            @Override
            @SuppressWarnings("unchecked")
            public void execute(String jobId, Map<String, Object> p) {
                java.util.Set<String> ids = new java.util.LinkedHashSet<>((List<String>) p.getOrDefault("relation_ids", List.of()));
                if (data != null) {
                    for (String e : (List<String>) p.getOrDefault("entity_ids", List.of())) {
                        ids.addAll(relationsOf(data, e));
                    }
                }
                for (String id : ids) {
                    try {
                        Corroborator.Result r = corroborator.relation(id);
                        if (r.changed()) {
                            tx.executeWithoutResult(s -> outbound.enqueue("strength", id, Map.of("relation_id", id, "strength", r.strength())));
                        }
                    } catch (DataClient.Rejected e) {
                        log.info("Skip recorroboration of {}: {}", id, e.code());
                    }
                }
            }
        };
    }

    @SuppressWarnings("unchecked")
    public static List<String> relationsOf(DataClient data, String entityId) {
        try {
            Map<String, Object> g = data.subgraph(Map.of("seed_ids", List.of(entityId), "depth", 1, "max_nodes", MAX_ENTITY_RELATIONS + 1));
            List<String> out = new java.util.ArrayList<>();
            for (Map<String, Object> e : (List<Map<String, Object>>) g.getOrDefault("edges", List.of())) {
                if ((entityId.equals(e.get("source_entity_id")) || entityId.equals(e.get("target_entity_id"))) && out.size() < MAX_ENTITY_RELATIONS) {
                    out.add(String.valueOf(e.get("id")));
                }
            }
            return out;
        } catch (DataClient.Rejected e) {
            log.info("Skip relations of {}: {}", entityId, e.code());
            return List.of();
        }
    }
}
