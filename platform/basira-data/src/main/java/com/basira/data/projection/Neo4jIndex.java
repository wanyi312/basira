package com.basira.data.projection;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 图谱在 Neo4j 中的投影（HTTP 事务接口 {@code /db/<库>/tx/commit}），只用于多跳遍历时快速找出候选关系：
 * <ul>
 *   <li>节点 {@code (:Entity {id, org_id, type, label, tier, state})}；</li>
 *   <li>关系 {@code [:REL {id, org_id, type, tier, state}]}；组织实体关联公共实体 {@code [:SAME_AS]}；被合并的实体
 *       {@code [:MERGED_INTO]} 指向保留的实体（遍历可以穿过它们，与 PostgreSQL 中的 same_as 虚拟边、合并解析一致）。</li>
 * </ul>
 * 遍历只经过本组织和 PUBLIC 的节点与边；返回的关系 ID 再由 PostgreSQL 按行级安全读取，Neo4j 中的数据不会直接返回给调用方。
 */
public class Neo4jIndex {

    private static final Set<String> INACTIVE = Set.of("denied", "expired", "revoked");

    private final HttpJson http;
    private final JdbcTemplate jdbc;
    private final String database;
    private volatile boolean ensured;

    public Neo4jIndex(HttpJson http, JdbcTemplate jdbc, String database) {
        this.http = http;
        this.jdbc = jdbc;
        this.database = database;
    }

    /** 唯一约束（同时是按 id 查找的索引）。 */
    public void ensureSchema() {
        if (!ensured) {
            run(List.of(stmt("CREATE CONSTRAINT basira_entity_id IF NOT EXISTS FOR (e:Entity) REQUIRE e.id IS UNIQUE", Map.of())));
            ensured = true;
        }
    }

    /** 在实体所属组织的上下文中调用：写入或删除一个实体节点及其 SAME_AS、MERGED_INTO 边。 */
    /** 删除某个组织的全部图遍历投影（组织归档）。 */
    public void deleteOrg(String orgId) {
        run(List.of(stmt("MATCH (e:Entity {org_id: $org}) DETACH DELETE e", Map.of("org", orgId)),
                stmt("MATCH ()-[r:REL {org_id: $org}]->() DELETE r", Map.of("org", orgId))));
    }

    public void projectEntity(String id) {
        ensureSchema();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, org_id, type, label, tier, state, public_entity_id, merged_into FROM gr_entity WHERE id = ?", id);
        if (rows.isEmpty()) {
            run(List.of(stmt("MATCH (e:Entity {id: $id}) DETACH DELETE e", Map.of("id", id))));
            return;
        }
        Map<String, Object> e = rows.get(0);
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("id", id);
        p.put("org", e.get("org_id"));
        p.put("type", e.get("type"));
        p.put("label", e.get("label"));
        p.put("tier", e.get("tier"));
        p.put("state", e.get("state"));
        p.put("pub", e.get("public_entity_id"));
        p.put("merged", e.get("merged_into"));
        run(List.of(
                stmt("MERGE (e:Entity {id: $id}) SET e.org_id = $org, e.type = $type, e.label = $label, e.tier = $tier, e.state = $state",
                        p),
                stmt("MATCH (e:Entity {id: $id})-[s:SAME_AS|MERGED_INTO]->() DELETE s", Map.of("id", id)),
                stmt("MATCH (e:Entity {id: $id}) WITH e WHERE $pub IS NOT NULL MERGE (t:Entity {id: $pub}) "
                        + "MERGE (e)-[s:SAME_AS]->(t) SET s.org_id = $org", p),
                stmt("MATCH (e:Entity {id: $id}) WITH e WHERE $merged IS NOT NULL MERGE (t:Entity {id: $merged}) "
                        + "MERGE (e)-[s:MERGED_INTO]->(t) SET s.org_id = $org", p)));
    }

    /** 在关系所属组织的上下文中调用：写入（端点可能因合并而改变，先删除再建）或删除一条关系。 */
    public void projectRelation(String id) {
        ensureSchema();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, org_id, type, tier, state, source_entity_id, target_entity_id FROM gr_relation WHERE id = ?", id);
        List<Map<String, Object>> stmts = new ArrayList<>();
        stmts.add(stmt("MATCH ()-[r:REL {id: $id}]->() DELETE r", Map.of("id", id)));
        if (!rows.isEmpty()) {
            Map<String, Object> r = rows.get(0);
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("id", id);
            p.put("org", r.get("org_id"));
            p.put("type", r.get("type"));
            p.put("tier", r.get("tier"));
            p.put("state", r.get("state"));
            p.put("src", r.get("source_entity_id"));
            p.put("dst", r.get("target_entity_id"));
            stmts.add(stmt("MERGE (s:Entity {id: $src}) MERGE (t:Entity {id: $dst}) "
                    + "CREATE (s)-[r:REL {id: $id}]->(t) SET r.org_id = $org, r.type = $type, r.tier = $tier, r.state = $state", p));
        }
        run(stmts);
    }

    /**
     * 子图的候选关系：从种子出发 {@code depth} 跳以内（合并边多算一跳）可达的、满足过滤条件的关系 ID。
     *
     * @param orgs          可见的组织（本组织和 PUBLIC）
     * @param tier          只取该层级（null 为不限）
     * @param relationTypes 只取这些类型（空为不限）
     */
    public Set<String> around(Collection<String> seeds, int depth, List<String> orgs, boolean includeInactive, String tier,
                              Collection<String> relationTypes, int limit) {
        String cypher = "MATCH (s:Entity) WHERE s.id IN $seeds "
                + "MATCH p = (s)-[*1.." + (Math.max(1, depth) + 1) + "]-(n) WHERE " + visible("p")
                + " UNWIND relationships(p) AS r WITH r WHERE type(r) = 'REL' RETURN DISTINCT r.id LIMIT $limit";
        return ids(cypher, params(orgs, includeInactive, tier, relationTypes, Map.of("seeds", List.copyOf(seeds), "limit", limit)));
    }

    /** 两个实体之间全部最短路径上的关系 ID。 */
    public Set<String> between(String from, String to, int maxDepth, List<String> orgs, boolean includeInactive, String tier,
                               Collection<String> relationTypes, int maxPaths) {
        String cypher = "MATCH (a:Entity {id: $from}), (b:Entity {id: $to}) "
                + "MATCH p = allShortestPaths((a)-[*.." + (Math.max(1, maxDepth) * 2) + "]-(b)) WHERE " + visible("p")
                + " WITH p LIMIT $limit UNWIND relationships(p) AS r WITH r WHERE type(r) = 'REL' RETURN DISTINCT r.id";
        return ids(cypher, params(orgs, includeInactive, tier, relationTypes, Map.of("from", from, "to", to, "limit", maxPaths * 4)));
    }

    /** 路径上的节点和边都必须可见；REL 边还要满足状态、层级、类型条件。 */
    static String visible(String p) {
        return "all(x IN nodes(" + p + ") WHERE x.org_id IN $orgs) AND all(r IN relationships(" + p + ") WHERE r.org_id IN $orgs "
                + "AND (type(r) <> 'REL' OR (($inactive OR NOT r.state IN $inactiveStates) AND ($tier IS NULL OR r.tier = $tier) "
                + "AND (size($types) = 0 OR r.type IN $types))))";
    }

    private static Map<String, Object> params(List<String> orgs, boolean includeInactive, String tier, Collection<String> types,
                                              Map<String, Object> extra) {
        Map<String, Object> p = new LinkedHashMap<>(extra);
        p.put("orgs", orgs);
        p.put("inactive", includeInactive);
        p.put("inactiveStates", List.copyOf(INACTIVE));
        p.put("tier", tier);
        p.put("types", types == null ? List.of() : List.copyOf(types));
        return p;
    }

    private Set<String> ids(String cypher, Map<String, Object> params) {
        JsonNode r = run(List.of(stmt(cypher, params)));
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode row : r.path("results").path(0).path("data")) {
            String id = row.path("row").path(0).asText(null);
            if (id != null) {
                out.add(id);
            }
        }
        return out;
    }

    private static Map<String, Object> stmt(String cypher, Map<String, Object> params) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("statement", cypher);
        m.put("parameters", params);
        return m;
    }

    private JsonNode run(List<Map<String, Object>> statements) {
        JsonNode r = http.send("POST", "/db/" + database + "/tx/commit", Map.of("statements", statements));
        if (r.path("errors").isArray() && !r.path("errors").isEmpty()) {
            throw new IllegalStateException("Neo4j error: " + r.path("errors").get(0).path("message").asText());
        }
        return r;
    }
}
