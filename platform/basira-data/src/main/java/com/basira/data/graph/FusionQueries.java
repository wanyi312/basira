package com.basira.data.graph;

import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 融合研判工作台用到的批量查询（doc/融合研判工作台与AI研判摘要设计.md 4.2）。都按调用方的组织和 RLS 执行。
 */
public class FusionQueries {

    static final int MAX_OBJECTS = 200;
    static final int MAX_PER_OBJECT = 5;
    static final int MAX_ASSETS = 20;
    static final int MAX_ENTITIES_PER_ASSET = 30;
    static final int MAX_BASIS = 100;
    static final Set<String> STATES = Set.of("pending_confirmation", "analyst_confirmed", "verified", "denied", "expired", "revoked",
            "superseded");

    private final JdbcTemplate jdbc;
    private final GraphQuery query;

    public FusionQueries(JdbcTemplate jdbc, GraphQuery query) {
        this.jdbc = jdbc;
        this.query = query;
    }

    /**
     * {@code POST /graph/evidence:query}：每个关系、实体的证据摘要。先给每个信源族各取最新的一条，名额还有剩余时再按时间补。
     * 返回 {@code {relations: {id: {total, items}}, entities: {...}}}。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> evidence(List<String> relationIds, List<String> entityIds, int perObject) {
        Guard.dataOrg();
        if (relationIds.size() > MAX_OBJECTS) {
            throw GraphService.bad("relation_ids");
        }
        if (entityIds.size() > MAX_OBJECTS) {
            throw GraphService.bad("entity_ids");
        }
        if (perObject < 1 || perObject > MAX_PER_OBJECT) {
            throw GraphService.bad("per_object");
        }
        Map<String, List<Map<String, Object>>> rows = new LinkedHashMap<>();
        Map<String, Integer> totals = new LinkedHashMap<>();
        if (!relationIds.isEmpty() || !entityIds.isEmpty()) {
            jdbc.query("""
                    SELECT e.id, e.relation_id, e.entity_id, e.source_family, e.captured_at, e.snippet, e.snippet_verified, e.method_tags, e.asset_id,
                           e.segment_id, e.total, a.title, a.classification, a.source_type, a.source_id, s.translation, s.translation_lang
                    FROM (SELECT g.*, row_number() OVER w AS rn, count(*) OVER (PARTITION BY coalesce(g.relation_id, g.entity_id)) AS total
                          FROM gr_evidence g
                          WHERE (g.relation_id = ANY (?) OR g.entity_id = ANY (?)) AND g.voided_at IS NULL
                          WINDOW w AS (PARTITION BY coalesce(g.relation_id, g.entity_id) ORDER BY g.captured_at DESC, g.id)) e
                    LEFT JOIN da_asset a ON a.id = e.asset_id
                    LEFT JOIN da_segment s ON s.id = e.segment_id
                    WHERE e.rn <= 30
                    ORDER BY e.captured_at DESC, e.id""", rs -> {
                String key = rs.getString("relation_id") != null ? "r:" + rs.getString("relation_id") : "e:" + rs.getString("entity_id");
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", rs.getString("id"));
                m.put("source_family", rs.getString("source_family"));
                m.put("captured_at", Sql.iso(rs, "captured_at"));
                m.put("snippet", rs.getString("snippet"));
                m.put("snippet_verified", rs.getObject("snippet_verified"));
                m.put("method_tags", Sql.strings(rs, "method_tags"));
                m.put("translation", rs.getString("translation"));
                m.put("translation_lang", rs.getString("translation_lang"));
                m.put("asset_id", rs.getString("asset_id"));
                m.put("segment_id", rs.getString("segment_id"));
                m.put("asset_title", rs.getString("title"));
                m.put("classification", rs.getString("classification"));
                m.put("source_type", rs.getString("source_type"));
                m.put("source_id", rs.getString("source_id"));
                rows.computeIfAbsent(key, k -> new ArrayList<>()).add(m);
                totals.put(key, rs.getInt("total"));
            }, (Object) relationIds.toArray(String[]::new), (Object) entityIds.toArray(String[]::new));
        }
        Map<String, Object> rel = new LinkedHashMap<>();
        Map<String, Object> ent = new LinkedHashMap<>();
        rows.forEach((key, list) -> {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("total", totals.get(key));
            v.put("items", pick(list, perObject));
            (key.startsWith("r:") ? rel : ent).put(key.substring(2), v);
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("relations", rel);
        out.put("entities", ent);
        return out;
    }

    /** 每个信源族各取最新的一条，再按时间补足；结果按时间倒序。 */
    static List<Map<String, Object>> pick(List<Map<String, Object>> newestFirst, int n) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<Object> families = new HashSet<>();
        for (Map<String, Object> e : newestFirst) {
            if (out.size() < n && families.add(e.get("source_family"))) {
                out.add(e);
            }
        }
        for (Map<String, Object> e : newestFirst) {
            if (out.size() >= n) {
                break;
            }
            if (!out.contains(e)) {
                out.add(e);
            }
        }
        out.sort((a, b) -> String.valueOf(b.get("captured_at")).compareTo(String.valueOf(a.get("captured_at"))));
        return out;
    }

    /**
     * {@code GET /assessments?basis_any=}：依据中含任一给定对象的结论（{@code type:id}，最多 100 个），可按状态过滤。
     * 用于疑似重复提示和 AI 研判的“已有结论”资料。
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> assessmentsByBasis(List<String> refs, List<String> states) {
        Guard.dataOrg();
        if (refs.isEmpty() || refs.size() > MAX_BASIS) {
            throw GraphService.bad("basis_any");
        }
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder();
        for (String r : refs) {
            String[] p = r.split(":", 2);
            if (p.length != 2 || !Set.of("entity", "relation").contains(p[0]) || !p[1].matches("[A-Za-z0-9_-]{1,40}")) {
                throw GraphService.bad("basis_any");
            }
            where.append(where.isEmpty() ? "" : " OR ").append("basis @> ?::jsonb");
            args.add("[{\"type\":\"" + p[0] + "\",\"id\":\"" + p[1] + "\"}]");
        }
        String sql = "SELECT id, title, statement, state, basis, valid_until, updated_at FROM gr_assessment WHERE (" + where + ")";
        if (states != null && !states.isEmpty()) {
            if (!STATES.containsAll(states)) {
                throw GraphService.bad("states");
            }
            sql += " AND state = ANY (?)";
            args.add(states.toArray(String[]::new));
        }
        sql += " ORDER BY updated_at DESC LIMIT 50";
        return jdbc.query(sql, (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("title", rs.getString("title"));
            m.put("statement", rs.getString("statement"));
            m.put("state", rs.getString("state"));
            m.put("basis", Sql.list(rs, "basis"));
            m.put("valid_until", Sql.iso(rs, "valid_until"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            return m;
        }, args.toArray());
    }

    /** {@code POST /assets/graph-objects}：这些素材的证据关联的实体（每个素材最多 30 个）和关系。不可见的素材跳过。 */
    @Transactional(readOnly = true)
    public Map<String, Object> graphObjects(List<String> assetIds) {
        Guard.dataOrg();
        if (assetIds.isEmpty() || assetIds.size() > MAX_ASSETS) {
            throw GraphService.bad("asset_ids");
        }
        Set<String> entities = new LinkedHashSet<>();
        Set<String> relations = new LinkedHashSet<>();
        List<String> found = new ArrayList<>();
        for (String id : new LinkedHashSet<>(assetIds)) {
            if (jdbc.queryForList("SELECT id FROM da_asset WHERE id = ?", String.class, id).isEmpty()) {
                continue;
            }
            found.add(id);
            Map<String, Object> g = query.assetGraph(id);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> rels = (List<Map<String, Object>>) g.get("relations");
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> ents = (List<Map<String, Object>>) g.get("entities");
            Set<String> mine = new LinkedHashSet<>();
            for (Map<String, Object> r : rels) {
                if (mine.size() >= MAX_ENTITIES_PER_ASSET) {
                    break;
                }
                relations.add((String) r.get("id"));
                mine.add((String) r.get("source_entity_id"));
                mine.add((String) r.get("target_entity_id"));
            }
            for (Map<String, Object> e : ents) {
                if (mine.size() >= MAX_ENTITIES_PER_ASSET) {
                    break;
                }
                mine.add((String) e.get("id"));
            }
            entities.addAll(mine);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asset_ids", found);
        out.put("entity_ids", new ArrayList<>(entities));
        out.put("relation_ids", new ArrayList<>(relations));
        return out;
    }
}
