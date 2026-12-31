package com.basira.biz.rule;

import com.basira.biz.client.DataClient;
import com.basira.biz.support.OrgScope;
import com.basira.biz.support.OrgStatus;
import com.basira.biz.watch.WatchIndex;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 图谱模式规则（4.1 {@code graph_pattern}）：处理 {@code data.graph.changed}，对每个变化的实体、关系计算事实并执行规则。
 * <ul>
 *   <li>事实：变化类型（新建或更新）、关系类型和状态、层级、两端（或实体本身）的类型、ID、名称，是否命中关注范围。</li>
 *   <li>组织的变化在本组织执行；公共图谱的变化在关注了相关实体的组织执行（与内容规则一致），已停用的组织除外。</li>
 *   <li>对象以服务令牌在事件所属组织中读取；一次事件最多处理 50 个对象。</li>
 * </ul>
 */
public class GraphPatternRules {

    private static final Logger log = LoggerFactory.getLogger(GraphPatternRules.class);
    static final int MAX_OBJECTS = 50;

    private final DataClient data;
    private final RuleRunner runner;
    private final WatchIndex watch;
    private final OrgScope orgScope;
    private final OrgStatus orgStatus;

    public GraphPatternRules(DataClient data, RuleRunner runner, WatchIndex watch, OrgScope orgScope, OrgStatus orgStatus) {
        this.data = data;
        this.runner = runner;
        this.watch = watch;
        this.orgScope = orgScope;
        this.orgStatus = orgStatus;
    }

    /** 在事件所属组织的上下文中调用。@return 产生或合并的告警数 */
    @SuppressWarnings("unchecked")
    public int onChange(Map<String, Object> event, Instant at) {
        String org = ContextHolder.require().orgId();
        if (!(event.get("objects") instanceof List<?> objects)) {
            return 0;
        }
        int n = 0;
        for (Object o : objects.subList(0, Math.min(MAX_OBJECTS, objects.size()))) {
            if (!(o instanceof Map<?, ?> m)) {
                continue;
            }
            String type = String.valueOf(m.get("object_type"));
            String id = String.valueOf(m.get("object_id"));
            if (!type.equals("entity") && !type.equals("relation")) {
                continue;
            }
            try {
                n += evaluate(org, type, id, event.get("reason") == null ? null : event.get("reason").toString(), at);
            } catch (DataClient.Rejected e) {
                // 已删除或不可见：跳过
            } catch (RuntimeException e) {
                log.warn("graph_pattern evaluation of {} {} failed: {}", type, id, e.toString());
            }
        }
        return n;
    }

    private int evaluate(String org, String type, String id, String reason, Instant at) {
        Map<String, Object> obj = type.equals("entity") ? data.entity(id) : data.relation(id);
        int version = obj.get("version") instanceof Number v ? v.intValue() : 1;
        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("change", type + (version <= 1 ? "_created" : "_updated"));
        facts.put("tier", obj.get("tier"));
        Set<String> entityIds = new LinkedHashSet<>();
        Set<String> entityTypes = new LinkedHashSet<>();
        List<String> labels = new ArrayList<>();
        Set<String> keys = new LinkedHashSet<>();
        String title;
        if (type.equals("entity")) {
            entityIds.add(id);
            add(entityTypes, obj.get("type"));
            add(labels, obj.get("label"));
            keys.addAll(strings(obj.get("match_keys")));
            title = String.valueOf(obj.getOrDefault("label", id));
        } else {
            facts.put("relation_type", obj.get("type"));
            facts.put("relation_state", obj.get("state"));
            List<String> names = new ArrayList<>();
            for (String end : List.of("source_entity_id", "target_entity_id")) {
                String eid = (String) obj.get(end);
                if (eid == null) {
                    continue;
                }
                entityIds.add(eid);
                try {
                    Map<String, Object> e = data.entity(eid);
                    add(entityTypes, e.get("type"));
                    add(labels, e.get("label"));
                    keys.addAll(strings(e.get("match_keys")));
                    names.add(String.valueOf(e.getOrDefault("label", eid)));
                } catch (DataClient.Rejected ex) {
                    names.add(eid);
                }
            }
            title = String.join(" → ", names) + "（" + obj.get("type") + "）";
        }
        facts.put("entity_id", entityIds);
        facts.put("entity_type", entityTypes);
        facts.put("label", labels);
        Map<String, List<String>> watchers = watch.match(new WatchIndex.Probe(entityIds, keys, String.join(" ", labels), List.of()));
        List<String> targets = Orgs.PUBLIC.equals(org)
                ? watchers.keySet().stream().filter(o -> !Orgs.isReserved(o) && !orgStatus.isDisabled(o)).toList() : List.of(org);
        Map<String, Object> subject = Map.of("type", type, "id", id, "org_id", org, "title", title);
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("object_type", type);
        evidence.put("object_id", id);
        evidence.put("version", version);
        if (reason != null) {
            evidence.put("reason", reason);
        }
        int n = 0;
        for (String target : targets) {
            Map<String, Object> f = new LinkedHashMap<>(facts);
            f.put("watchlist_hit", watchers.containsKey(target));
            Map<String, Object> ev = new LinkedHashMap<>(evidence);
            ev.put("watchlist", watchers.getOrDefault(target, List.of()));
            List<String> hits = target.equals(org) ? runner.run("graph_pattern", f, type + ":" + id, subject, title, ev, at)
                    : orgScope.call(target, () -> runner.run("graph_pattern", f, type + ":" + id, subject, title, ev, at));
            n += hits.size();
        }
        return n;
    }

    private static void add(java.util.Collection<String> c, Object v) {
        if (v != null) {
            c.add(v.toString());
        }
    }

    private static List<String> strings(Object v) {
        return v instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
    }
}
