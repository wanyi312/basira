package com.basira.data.graph;

import static com.basira.data.graph.GraphService.bad;
import static com.basira.data.graph.GraphService.strings;
import static com.basira.data.graph.GraphService.time;

import com.basira.data.config.DataProperties;
import com.basira.data.ontology.OntologyStore;
import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import com.basira.sdk.core.text.MatchKeys;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 图谱查询。本批直接查 PostgreSQL（Neo4j 投影未实现，见第 10 章）；行级安全保证可见范围 = 本组织 + 公共图谱。
 * 组织实体与公共实体的关联（{@code public_entity_id}）作为虚拟边 {@code same_as} 返回，被合并的公共实体解析到保留的实体。
 */
public class GraphQuery {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(GraphQuery.class);

    private final JdbcTemplate jdbc;
    private final GraphRows rows;
    private final OntologyStore ontology;
    private final DataProperties.Query cfg;

    private com.basira.data.projection.Neo4jIndex neo4j;

    /** 部署了 Neo4j 时（{@code data.graph.engine=neo4j}），多跳遍历先由 Neo4j 找出候选关系。 */
    public void setNeo4j(com.basira.data.projection.Neo4jIndex neo4j) {
        this.neo4j = neo4j;
    }

    /**
     * Neo4j 只用来预先缩小候选关系，遍历本身始终在库中进行。Neo4j 不可用时不再报错（第 3 批实测第 27 项）：
     * 原来图查询返回 500，融合查已有关系失败，消息重试 2 分钟后进死信，素材再也不会融合。
     * 现在不加预筛，直接在库中遍历（结果完整，只是慢一些）。
     */
    private Set<String> prefilter(java.util.function.Supplier<Set<String>> query) {
        try {
            return query.get();
        } catch (RuntimeException e) {
            long now = System.currentTimeMillis();
            if (now - lastNeo4jWarn > 60_000) {
                lastNeo4jWarn = now;
                log.warn("Neo4j prefilter unavailable, traversing in PostgreSQL only: {}", e.toString());
            }
            return null;
        }
    }

    private volatile long lastNeo4jWarn;

    /** 本次查询只考虑这些关系（Neo4j 给出的候选）；为 null 时不限制。线程内有效。 */
    private static final ThreadLocal<Set<String>> ALLOWED = new ThreadLocal<>();

    private static List<String> visibleOrgs() {
        String org = com.basira.sdk.context.ContextHolder.require().orgId();
        return com.basira.sdk.context.Orgs.PUBLIC.equals(org) ? List.of(org) : List.of(org, com.basira.sdk.context.Orgs.PUBLIC);
    }

    public GraphQuery(JdbcTemplate jdbc, GraphRows rows, OntologyStore ontology, DataProperties props) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.ontology = ontology;
        this.cfg = props.getQuery();
    }

    /** 相邻关系中不计入的状态。 */
    private static final List<String> DEAD_RELATION_STATES = List.of("denied", "expired", "revoked");

    /**
     * 可能与该实体是同一目标的本组织实体（doc/实体手工合并设计.md 第 10 节）：
     * 类型相同或互为上下级、未被合并、未否决；列出相同的属性（去掉空格和符号、不分大小写比较）和共同的相邻实体。
     * 参数：{@code properties} 要比较的属性（最多 20 个）；{@code min_shared_neighbors}（默认 3）；
     * {@code max_neighbor_degree} 相邻实体超过这么多条关系就不计入（默认 200）。最多返回 20 个候选。
     */
    @Transactional(readOnly = true)
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> similar(String id, Map<String, Object> in) {
        Guard.dataOrg();
        Map<String, Object> self = rows.entity(id, false);
        if (self == null) {
            throw GraphRows.notFound();
        }
        List<String> props = strings(in.get("properties"));
        if (props.size() > 20) {
            throw bad("properties");
        }
        int minShared = in.get("min_shared_neighbors") instanceof Number n ? n.intValue() : 3;
        int maxDegree = in.get("max_neighbor_degree") instanceof Number n ? n.intValue() : 200;
        if (minShared < 1 || minShared > 50 || maxDegree < 1 || maxDegree > 10000) {
            throw bad("min_shared_neighbors/max_neighbor_degree");
        }
        String org = (String) self.get("org_id");
        String type = (String) self.get("type");
        var onto = ontology.current();
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        java.util.function.Function<String, Map<String, Object>> cand = cid -> out.computeIfAbsent(cid, k -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("entity_id", k);
            m.put("shared_properties", new LinkedHashMap<String, Object>());
            m.put("shared_neighbors", new ArrayList<String>());
            return m;
        });
        // 1. 相同的属性
        if (!props.isEmpty()) {
            jdbc.query("""
                    WITH mine AS (
                      SELECT kv.key, lower(regexp_replace(kv.value, '[^[:alnum:]]', '', 'g')) AS v
                      FROM gr_entity e, jsonb_each_text(e.properties) kv WHERE e.id = ? AND kv.key = ANY (?))
                    SELECT o.id, kv.key, kv.value FROM gr_entity o CROSS JOIN LATERAL jsonb_each_text(o.properties) kv
                    JOIN mine m ON m.key = kv.key AND m.v = lower(regexp_replace(kv.value, '[^[:alnum:]]', '', 'g')) AND m.v <> ''
                    WHERE o.org_id = ? AND o.id <> ? AND o.state NOT IN ('merged', 'denied') ORDER BY o.id LIMIT 200""", rs -> {
                ((Map<String, Object>) cand.apply(rs.getString(1)).get("shared_properties")).put(rs.getString(2), rs.getString(3));
            }, id, Sql.array(props), org, id);
        }
        // 2. 共同的相邻实体（不计已否决、过期、撤销的关系和高连接度的相邻实体）
        List<String> neighbors = jdbc.queryForList("""
                SELECT nb FROM (
                  SELECT CASE WHEN source_entity_id = ? THEN target_entity_id ELSE source_entity_id END AS nb
                  FROM gr_relation WHERE (source_entity_id = ? OR target_entity_id = ?) AND state <> ALL (?)
                ) x WHERE nb <> ? GROUP BY nb""", String.class, id, id, id, Sql.array(DEAD_RELATION_STATES), id);
        Set<String> direct = new LinkedHashSet<>(neighbors);
        if (!neighbors.isEmpty()) {
            jdbc.query("""
                    WITH nb AS (
                      SELECT n FROM unnest(?::varchar[]) n
                      WHERE (SELECT count(*) FROM gr_relation r WHERE (r.source_entity_id = n OR r.target_entity_id = n)
                               AND r.state <> ALL (?)) <= ?)
                    SELECT c, count(DISTINCT n) AS shared, (array_agg(DISTINCT n))[1:10] FROM (
                      SELECT nb.n, CASE WHEN r.source_entity_id = nb.n THEN r.target_entity_id ELSE r.source_entity_id END AS c
                      FROM nb JOIN gr_relation r ON (r.source_entity_id = nb.n OR r.target_entity_id = nb.n) AND r.state <> ALL (?)
                    ) x WHERE c <> ? GROUP BY c HAVING count(DISTINCT n) >= ? ORDER BY shared DESC, c LIMIT 50""", rs -> {
                Map<String, Object> m = cand.apply(rs.getString(1));
                m.put("shared_neighbor_count", rs.getInt(2));
                ((List<String>) m.get("shared_neighbors")).addAll(java.util.Arrays.asList((String[]) rs.getArray(3).getArray()));
            }, Sql.array(neighbors), Sql.array(DEAD_RELATION_STATES), maxDegree, Sql.array(DEAD_RELATION_STATES), id, minShared);
        }
        // 3. 只留本组织、类型兼容、有效的候选；补上名称、类型、相邻数、是否直接相连
        List<Map<String, Object>> result = new ArrayList<>();
        for (Map<String, Object> m : out.values()) {
            String cid = (String) m.get("entity_id");
            Map<String, Object> e = rows.entity(cid, false);
            if (e == null || !org.equals(e.get("org_id")) || "merged".equals(e.get("state")) || "denied".equals(e.get("state"))) {
                continue;
            }
            String t = (String) e.get("type");
            if (!onto.isA(type, t) && !onto.isA(t, type)) {
                continue;
            }
            m.put("label", e.get("label"));
            m.put("type", t);
            m.put("directly_related", direct.contains(cid));
            m.put("neighbor_count", direct.size());
            m.put("candidate_neighbor_count", jdbc.queryForObject("""
                    SELECT count(DISTINCT CASE WHEN source_entity_id = ? THEN target_entity_id ELSE source_entity_id END)
                    FROM gr_relation WHERE (source_entity_id = ? OR target_entity_id = ?) AND state <> ALL (?)""", Integer.class,
                    cid, cid, cid, Sql.array(DEAD_RELATION_STATES)));
            m.putIfAbsent("shared_neighbor_count", 0);
            result.add(m);
            if (result.size() >= 20) {
                break;
            }
        }
        return result;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> entity(String id) {
        Guard.dataOrg();
        Map<String, Object> e = rows.entity(id, false);
        if (e == null) {
            throw GraphRows.notFound();
        }
        Map<String, Object> out = new LinkedHashMap<>(e);
        out.put("public_entity_id", resolveMerged((String) e.get("public_entity_id")));
        out.put("evidence_count", jdbc.queryForObject("SELECT count(*) FROM gr_evidence WHERE entity_id = ? AND voided_at IS NULL", Integer.class, id));
        // 属性冲突（评审 R5-P04）：同一属性有不同来源的不同取值，属性 → 取值个数
        out.put("property_conflicts", new PropertyValues(jdbc, null).conflicts(id));
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> relation(String id) {
        Guard.dataOrg();
        Map<String, Object> r = rows.relation(id, false);
        if (r == null) {
            throw GraphRows.notFound();
        }
        Map<String, Object> out = new LinkedHashMap<>(r);
        out.put("evidence_count", jdbc.queryForObject("SELECT count(*) FROM gr_evidence WHERE relation_id = ? AND voided_at IS NULL", Integer.class, id));
        return out;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> versions(String type, String id) {
        Guard.dataOrg();
        if (rows.object(type, id, false) == null) {
            throw GraphRows.notFound();
        }
        return jdbc.query("""
                SELECT version, changed_by, changed_at, reason, approval_id, diff FROM da_object_version
                WHERE object_type = ? AND object_id = ? ORDER BY version DESC""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", rs.getInt("version"));
            m.put("changed_by", rs.getString("changed_by"));
            m.put("changed_at", Sql.iso(rs, "changed_at"));
            m.put("reason", rs.getString("reason"));
            m.put("approval_id", rs.getString("approval_id"));
            m.put("diff", Sql.map(rs, "diff"));
            return m;
        }, type, id);
    }

    /**
     * {@code GET /graph/resolve?keys=}：按匹配键找可能对应的实体，供业务服务消歧。调用方可以给原始名称（{@code names}）
     * 由本服务按同一规则归一化，也可以直接给匹配键。识别码命中排在名称命中之前。
     * {@code include_denied=true} 时也返回已否决的实体（state=denied），供融合识别“分析员已否决的对象”（评审 Z49）。
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> resolve(List<String> keys, List<String> names, String type) {
        return resolve(keys, names, type, false);
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> resolve(List<String> keys, List<String> names, String type, boolean includeDenied) {
        Guard.dataOrg();
        Set<String> all = new LinkedHashSet<>(keys == null ? List.of() : keys);
        if (names != null) {
            names.forEach(n -> {
                String k = MatchKeys.nameKey(n);
                if (k != null) {
                    all.add(k);
                }
            });
        }
        if (all.isEmpty() || all.size() > 100) {
            throw bad("keys");
        }
        String typeFilter = "";
        List<Object> args = new ArrayList<>();
        args.add(Sql.array(all));
        if (type != null) {
            Set<String> types = ontology.current().withDescendants(type);
            typeFilter = " AND type = ANY (?)";
            args.add(Sql.array(types));
        }
        List<Map<String, Object>> found = jdbc.query("SELECT * FROM gr_entity WHERE match_keys && ?::text[] AND state NOT IN ('merged', 'denied')"
                .replace("'merged', 'denied'", includeDenied ? "'merged'" : "'merged', 'denied'") + typeFilter + " LIMIT 50", (rs, i) -> GraphRows.entityView(rs), args.toArray());
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : found) {
            List<String> matched = strings(e.get("match_keys")).stream().filter(all::contains).toList();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("entity", e);
            m.put("matched_keys", matched);
            m.put("identifier_match", matched.stream().anyMatch(k -> k.startsWith("id:")));
            out.add(m);
        }
        out.sort((a, b) -> {
            int c = Boolean.compare((boolean) b.get("identifier_match"), (boolean) a.get("identifier_match"));
            if (c != 0) {
                return c;
            }
            c = Integer.compare(((List<?>) b.get("matched_keys")).size(), ((List<?>) a.get("matched_keys")).size());
            return c != 0 ? c : Boolean.compare(!"PUBLIC".equals(((Map<?, ?>) b.get("entity")).get("org_id")),
                    !"PUBLIC".equals(((Map<?, ?>) a.get("entity")).get("org_id")));
        });
        return out.size() > 20 ? out.subList(0, 20) : out;
    }

    /**
     * 实体列表（{@code GET /graph/entities}），供浏览：可按组织、类型过滤，{@code q} 模糊匹配。
     * 模糊匹配：按空白拆成词，每个词都要命中名称、别名或标识之一，不分大小写；另外忽略标点和空格再比一次，
     * 所以 “woody williams” 能找到 USS Hershel "Woody" Williams，“hc130” 能找到 HC-130J。
     * 排序：名称完全相同、名称开头相同、名称包含、仅别名或标识命中；同档按关系数、最近出现时间。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> listEntities(String q, String type, String org, int offset, int limit) {
        Guard.dataOrg();
        if (offset < 0 || offset > 100_000 || limit < 1 || limit > 200) {
            throw bad("limit");
        }
        if (q != null && q.strip().length() > 200) {
            throw bad("q");
        }
        StringBuilder where = new StringBuilder("e.state NOT IN ('merged', 'denied')");
        List<Object> args = new ArrayList<>();
        if (org != null && !org.isBlank()) {
            where.append(" AND e.org_id = ?");
            args.add(org);
        }
        if (type != null && !type.isBlank()) {
            where.append(" AND e.type = ANY (?)");
            args.add(Sql.array(ontology.current().withDescendants(type)));
        }
        List<String> tokens = q == null ? List.of() : java.util.Arrays.stream(q.strip().split("\\s+")).filter(t -> !t.isEmpty()).limit(8).toList();
        String hay = "(e.label || ' ' || array_to_string(e.aliases, ' ') || ' ' || e.identifiers::text)";
        for (String t : tokens) {
            String compact = t.toLowerCase(java.util.Locale.ROOT).replaceAll("[\\p{P}\\p{S}\\s]", "");
            where.append(" AND (").append(hay).append(" ILIKE ?");
            args.add("%" + Sql.likeEscape(t) + "%");
            if (!compact.isEmpty()) {
                where.append(" OR regexp_replace(lower(").append(hay).append("), '[[:punct:][:space:]]', '', 'g') LIKE ?");
                args.add("%" + Sql.likeEscape(compact) + "%");
            }
            where.append(")");
        }
        String full = q == null ? "" : q.strip().toLowerCase(java.util.Locale.ROOT);
        String rank = tokens.isEmpty() ? "0"
                : "CASE WHEN lower(e.label) = ? THEN 0 WHEN lower(e.label) LIKE ? THEN 1 WHEN lower(e.label) LIKE ? THEN 2 ELSE 3 END";
        List<Object> all = new ArrayList<>();
        if (!tokens.isEmpty()) {
            all.add(full);
            all.add(Sql.likeEscape(full) + "%");
            all.add("%" + Sql.likeEscape(full) + "%");
        }
        all.addAll(args);
        all.add(limit + 1);
        all.add(offset);
        Sql.timeout(jdbc, cfg.getStatementTimeoutMs());
        try {
            List<Map<String, Object>> found = jdbc.query("""
                    SELECT e.*, %s AS rank, count(*) OVER () AS total,
                           (SELECT count(*) FROM gr_relation r WHERE (r.source_entity_id = e.id OR r.target_entity_id = e.id)
                              AND r.state NOT IN ('denied', 'revoked', 'expired')) AS relation_count
                    FROM gr_entity e WHERE %s
                    ORDER BY rank, relation_count DESC, e.last_seen DESC NULLS LAST, e.id
                    LIMIT ? OFFSET ?""".formatted(rank, where), (rs, i) -> {
                Map<String, Object> m = GraphRows.entityView(rs);
                m.put("relation_count", rs.getLong("relation_count"));
                m.put("_total", rs.getLong("total"));
                return m;
            }, all.toArray());
            boolean more = found.size() > limit;
            List<Map<String, Object>> page = new ArrayList<>(more ? found.subList(0, limit) : found);
            long total = page.isEmpty() ? 0 : (long) page.get(0).get("_total");
            page.forEach(m -> m.remove("_total"));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("items", page);
            out.put("total", total);
            out.put("has_more", more);
            return out;
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        }
    }

    // ---------------------------------------------------------------- 子图与路径

    /** 查询条件。 */
    record Filter(String tier, Set<String> relationTypes, Instant from, Instant to, boolean includeInactive) {
    }

    static Filter filter(Map<String, Object> in) {
        String tier = in.get("tier") == null ? null : in.get("tier").toString();
        if (tier != null && !Set.of("CANDIDATE", "TRUSTED").contains(tier)) {
            throw bad("tier");
        }
        Set<String> types = in.get("relation_types") == null ? Set.of() : new LinkedHashSet<>(strings(in.get("relation_types")));
        return new Filter(tier, types, time(in.get("from")), time(in.get("to")), Boolean.TRUE.equals(in.get("include_inactive")));
    }

    /** {@code POST /graph/subgraph}。 */
    @Transactional(readOnly = true)
    public Map<String, Object> subgraph(Map<String, Object> in) {
        Guard.dataOrg();
        List<String> seeds = strings(in.get("seed_ids"));
        if (seeds.isEmpty() || seeds.size() > 50) {
            throw bad("seed_ids");
        }
        int depth = in.get("depth") == null ? 1 : ((Number) in.get("depth")).intValue();
        if (depth < 0 || depth > cfg.getMaxSubgraphDepth()) {
            throw bad("depth");
        }
        int maxNodes = Math.min(cfg.getMaxSubgraphNodes(),
                in.get("max_nodes") == null ? cfg.getMaxSubgraphNodes() : ((Number) in.get("max_nodes")).intValue());
        Filter f = filter(in);
        Sql.timeout(jdbc, cfg.getStatementTimeoutMs() * 2);
        try {
            if (neo4j != null) {
                ALLOWED.set(prefilter(() -> neo4j.around(seeds, depth, visibleOrgs(), f.includeInactive(), f.tier(), f.relationTypes(), 20_000)));
            }
            Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
            Map<String, Map<String, Object>> edges = new LinkedHashMap<>();
            boolean truncated = false;
            Set<String> frontier = new LinkedHashSet<>();
            for (Map<String, Object> e : loadEntities(seeds)) {
                nodes.put((String) e.get("id"), e);
                frontier.add((String) e.get("id"));
            }
            for (int d = 0; d < depth && !frontier.isEmpty() && !truncated; d++) {
                Set<String> next = new LinkedHashSet<>();
                for (Map<String, Object> edge : neighbours(frontier, f)) {
                    String a = (String) edge.get("source_entity_id");
                    String b = (String) edge.get("target_entity_id");
                    for (String n : List.of(a, b)) {
                        if (!nodes.containsKey(n) && !next.contains(n)) {
                            if (nodes.size() + next.size() >= maxNodes) {
                                truncated = true;
                                continue;
                            }
                            next.add(n);
                        }
                    }
                    if (!truncated || (nodes.containsKey(a) || next.contains(a)) && (nodes.containsKey(b) || next.contains(b))) {
                        edges.putIfAbsent((String) edge.get("id"), edge);
                    }
                }
                for (Map<String, Object> e : loadEntities(next)) {
                    nodes.put((String) e.get("id"), e);
                }
                frontier = next;
            }
            // 只保留两端都在结果中的边
            edges.values().removeIf(e -> !nodes.containsKey(e.get("source_entity_id")) || !nodes.containsKey(e.get("target_entity_id")));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("nodes", new ArrayList<>(nodes.values()));
            out.put("edges", new ArrayList<>(edges.values()));
            out.put("truncated", truncated);
            return out;
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        } finally {
            ALLOWED.remove();
        }
    }

    /** {@code POST /graph/paths}：两个实体之间的最短路径（广度优先，最多 {@code max_paths} 条）。 */
    @Transactional(readOnly = true)
    public Map<String, Object> paths(Map<String, Object> in) {
        Guard.dataOrg();
        String from = GraphService.requireText(in, "from_id", 40);
        String to = GraphService.requireText(in, "to_id", 40);
        int maxDepth = in.get("max_depth") == null ? cfg.getMaxPathDepth()
                : Math.min(cfg.getMaxPathDepth(), ((Number) in.get("max_depth")).intValue());
        Filter f = filter(in);
        if (loadEntities(List.of(from, to)).size() < (from.equals(to) ? 1 : 2)) {
            throw GraphRows.notFound();
        }
        Sql.timeout(jdbc, cfg.getStatementTimeoutMs() * 2);
        try {
            if (neo4j != null) {
                ALLOWED.set(prefilter(() -> neo4j.between(from, to, maxDepth, visibleOrgs(), f.includeInactive(), f.tier(),
                        f.relationTypes(), cfg.getMaxPaths())));
            }
            // 逐层展开，记录每个节点的全部最短前驱，最后回溯出路径
            Map<String, Integer> dist = new HashMap<>();
            Map<String, List<Map<String, Object>>> preds = new HashMap<>();
            dist.put(from, 0);
            Set<String> frontier = Set.of(from);
            int visited = 1;
            boolean truncated = false;
            for (int d = 1; d <= maxDepth && !frontier.isEmpty() && !dist.containsKey(to); d++) {
                Set<String> next = new LinkedHashSet<>();
                for (Map<String, Object> edge : neighbours(frontier, f)) {
                    String a = (String) edge.get("source_entity_id");
                    String b = (String) edge.get("target_entity_id");
                    for (String[] dir : List.of(new String[] {a, b}, new String[] {b, a})) {
                        if (!frontier.contains(dir[0])) {
                            continue;
                        }
                        Integer known = dist.get(dir[1]);
                        if (known == null) {
                            if (visited >= cfg.getMaxSubgraphNodes() * 4) {
                                truncated = true;
                                continue;
                            }
                            dist.put(dir[1], d);
                            visited++;
                            next.add(dir[1]);
                        }
                        if (dist.get(dir[1]) != null && dist.get(dir[1]) == d) {
                            preds.computeIfAbsent(dir[1], k -> new ArrayList<>()).add(Map.of("from", dir[0], "edge", edge));
                        }
                    }
                }
                frontier = next;
            }
            List<Map<String, Object>> paths = new ArrayList<>();
            if (dist.containsKey(to)) {
                Deque<Object[]> stack = new ArrayDeque<>();
                stack.push(new Object[] {to, new ArrayList<Map<String, Object>>()});
                while (!stack.isEmpty() && paths.size() < cfg.getMaxPaths()) {
                    Object[] cur = stack.pop();
                    String node = (String) cur[0];
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> tail = (List<Map<String, Object>>) cur[1];
                    if (node.equals(from)) {
                        List<Map<String, Object>> edges = new ArrayList<>(tail);
                        java.util.Collections.reverse(edges);
                        List<String> nodeIds = new ArrayList<>();
                        nodeIds.add(from);
                        String at = from;
                        for (Map<String, Object> e : edges) {
                            at = at.equals(e.get("source_entity_id")) ? (String) e.get("target_entity_id") : (String) e.get("source_entity_id");
                            nodeIds.add(at);
                        }
                        paths.add(Map.of("node_ids", nodeIds, "edges", edges));
                        continue;
                    }
                    for (Map<String, Object> p : preds.getOrDefault(node, List.of())) {
                        List<Map<String, Object>> t = new ArrayList<>(tail);
                        @SuppressWarnings("unchecked")
                        Map<String, Object> edge = (Map<String, Object>) p.get("edge");
                        t.add(edge);
                        stack.push(new Object[] {p.get("from"), t});
                    }
                }
            }
            Set<String> ids = new LinkedHashSet<>();
            paths.forEach(p -> ids.addAll(strings(p.get("node_ids"))));
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("paths", paths);
            out.put("nodes", loadEntities(ids));
            out.put("truncated", truncated);
            return out;
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        } finally {
            ALLOWED.remove();
        }
    }

    /** 与一组实体相连的边：真实关系 + 组织实体与公共实体之间的 same_as 虚拟边。 */
    private List<Map<String, Object>> neighbours(Collection<String> ids, Filter f) {
        if (ids.isEmpty()) {
            return List.of();
        }
        StringBuilder sql = new StringBuilder("SELECT * FROM gr_relation WHERE (source_entity_id = ANY (?) OR target_entity_id = ANY (?))");
        List<Object> args = new ArrayList<>(List.of(Sql.array(ids), Sql.array(ids)));
        Set<String> allowed = ALLOWED.get();
        if (allowed != null) {
            sql.append(" AND id = ANY (?)");
            args.add(Sql.array(allowed));
        }
        if (!f.includeInactive()) {
            sql.append(" AND state NOT IN ('denied', 'expired', 'revoked')");
        }
        if (f.tier() != null) {
            sql.append(" AND tier = ?");
            args.add(f.tier());
        }
        if (!f.relationTypes().isEmpty()) {
            sql.append(" AND type = ANY (?)");
            args.add(Sql.array(f.relationTypes()));
        }
        if (f.from() != null) {
            sql.append(" AND coalesce(last_seen, valid_to, updated_at) >= ?");
            args.add(Sql.ts(f.from()));
        }
        if (f.to() != null) {
            sql.append(" AND coalesce(first_seen, valid_from, created_at) <= ?");
            args.add(Sql.ts(f.to()));
        }
        sql.append(" LIMIT 5000");
        List<Map<String, Object>> edges = new ArrayList<>(jdbc.query(sql.toString(), (rs, i) -> GraphRows.relationView(rs), args.toArray()));
        // same_as：本组织实体 → 公共实体，以及公共实体 ← 本组织实体
        jdbc.query("""
                SELECT id, public_entity_id FROM gr_entity
                WHERE public_entity_id IS NOT NULL AND state NOT IN ('merged', 'denied')
                  AND (id = ANY (?) OR public_entity_id = ANY (?))""", rs -> {
            String pub = resolveMerged(rs.getString(2));
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", "same_as:" + rs.getString(1));
            e.put("source_entity_id", rs.getString(1));
            e.put("target_entity_id", pub);
            e.put("type", "same_as");
            e.put("virtual", true);
            edges.add(e);
        }, Sql.array(ids), Sql.array(ids));
        return edges;
    }

    private List<Map<String, Object>> loadEntities(Collection<String> ids) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT * FROM gr_entity WHERE id = ANY (?) AND state <> 'merged'",
                (rs, i) -> GraphRows.entityView(rs), (Object) Sql.array(ids));
    }

    /** 被合并的公共实体沿 merged_into 找到保留的实体（最多 10 层）。 */
    private String resolveMerged(String id) {
        String cur = id;
        for (int i = 0; cur != null && i < 10; i++) {
            List<String> next = jdbc.query("SELECT merged_into FROM gr_entity WHERE id = ?", (rs, n) -> rs.getString(1), cur);
            if (next.isEmpty() || next.get(0) == null) {
                return cur;
            }
            cur = next.get(0);
        }
        return cur;
    }

    // ---------------------------------------------------------------- 时间线与溯源

    /** {@code GET /graph/timeline}：实体相关的关系和证据，按时间排序。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> timeline(String entityId, Instant from, Instant to) {
        Guard.dataOrg();
        if (rows.entity(entityId, false) == null) {
            throw GraphRows.notFound();
        }
        StringBuilder sql = new StringBuilder("""
                SELECT e.id AS evidence_id, e.captured_at, e.source_family, e.snippet, e.snippet_verified, e.method_tags, e.asset_id, e.relation_id,
                       e.entity_id,
                       r.type AS relation_type, r.source_entity_id, r.target_entity_id, r.state, r.tier
                FROM gr_evidence e LEFT JOIN gr_relation r ON r.id = e.relation_id
                WHERE e.voided_at IS NULL AND (e.entity_id = ? OR r.source_entity_id = ? OR r.target_entity_id = ?)""");
        List<Object> args = new ArrayList<>(List.of(entityId, entityId, entityId));
        if (from != null) {
            sql.append(" AND e.captured_at >= ?");
            args.add(Sql.ts(from));
        }
        if (to != null) {
            sql.append(" AND e.captured_at <= ?");
            args.add(Sql.ts(to));
        }
        sql.append(" ORDER BY e.captured_at LIMIT 1000");
        return jdbc.query(sql.toString(), (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("at", Sql.iso(rs, "captured_at"));
            m.put("evidence_id", rs.getString("evidence_id"));
            m.put("source_family", rs.getString("source_family"));
            m.put("snippet", rs.getString("snippet"));
            m.put("snippet_verified", rs.getObject("snippet_verified"));
            m.put("method_tags", Sql.strings(rs, "method_tags"));
            m.put("asset_id", rs.getString("asset_id"));
            m.put("relation_id", rs.getString("relation_id"));
            m.put("relation_type", rs.getString("relation_type"));
            m.put("source_entity_id", rs.getString("source_entity_id"));
            m.put("target_entity_id", rs.getString("target_entity_id"));
            m.put("relation_state", rs.getString("state"));
            m.put("tier", rs.getString("tier"));
            return m;
        }, args.toArray());
    }

    /**
     * {@code GET /assets/{id}/graph}：由这条素材的证据得到的实体和关系（文档情报中心、音频分析台的“本文档关系图谱”）。
     * 只返回调用者能看到的图谱对象（本组织图谱；公共素材在公共图谱中的对象对所有组织可读）。已合并的实体不返回。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> assetGraph(String assetId) {
        Guard.dataOrg();
        List<Map<String, Object>> relations = jdbc.query("""
                SELECT r.id, r.org_id, r.type, r.source_entity_id, r.target_entity_id, r.tier, r.state, r.version,
                       r.machine_confidence, r.corroboration_strength, r.valid_from, r.valid_to,
                       (SELECT e.snippet FROM gr_evidence e WHERE e.relation_id = r.id AND e.asset_id = ? AND e.voided_at IS NULL ORDER BY e.captured_at LIMIT 1) AS snippet,
                       (SELECT e.snippet_verified FROM gr_evidence e WHERE e.relation_id = r.id AND e.asset_id = ? AND e.voided_at IS NULL ORDER BY e.captured_at LIMIT 1) AS snippet_verified,
                       (SELECT e.segment_id FROM gr_evidence e WHERE e.relation_id = r.id AND e.asset_id = ? AND e.voided_at IS NULL ORDER BY e.captured_at LIMIT 1) AS segment_id
                FROM gr_relation r
                WHERE r.id IN (SELECT relation_id FROM gr_evidence WHERE asset_id = ? AND relation_id IS NOT NULL AND voided_at IS NULL)
                ORDER BY r.created_at LIMIT 500""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("type", rs.getString("type"));
            m.put("source_entity_id", rs.getString("source_entity_id"));
            m.put("target_entity_id", rs.getString("target_entity_id"));
            m.put("tier", rs.getString("tier"));
            m.put("state", rs.getString("state"));
            m.put("version", rs.getInt("version"));
            m.put("machine_confidence", rs.getObject("machine_confidence") == null ? null : rs.getDouble("machine_confidence"));
            m.put("corroboration_strength", rs.getString("corroboration_strength"));
            m.put("valid_from", Sql.iso(rs, "valid_from"));
            m.put("valid_to", Sql.iso(rs, "valid_to"));
            m.put("snippet", rs.getString("snippet"));
            m.put("snippet_verified", rs.getObject("snippet_verified"));
            m.put("segment_id", rs.getString("segment_id"));
            return m;
        }, assetId, assetId, assetId, assetId);
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        jdbc.query("SELECT entity_id FROM gr_evidence WHERE asset_id = ? AND entity_id IS NOT NULL AND voided_at IS NULL", rs -> {
            ids.add(rs.getString(1));
        }, assetId);
        for (Map<String, Object> r : relations) {
            ids.add((String) r.get("source_entity_id"));
            ids.add((String) r.get("target_entity_id"));
        }
        List<Map<String, Object>> entities = ids.isEmpty() ? List.of() : jdbc.query("""
                SELECT id, org_id, type, label, aliases, tier, state, version, machine_confidence, public_entity_id
                FROM gr_entity WHERE id = ANY (?) AND state <> 'merged' ORDER BY label""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("type", rs.getString("type"));
            m.put("label", rs.getString("label"));
            m.put("aliases", Sql.strings(rs, "aliases"));
            m.put("tier", rs.getString("tier"));
            m.put("state", rs.getString("state"));
            m.put("version", rs.getInt("version"));
            m.put("machine_confidence", rs.getObject("machine_confidence") == null ? null : rs.getDouble("machine_confidence"));
            m.put("public_entity_id", rs.getString("public_entity_id"));
            return m;
        }, (Object) ids.toArray(String[]::new));
        java.util.Set<String> visible = new java.util.HashSet<>();
        entities.forEach(e -> visible.add((String) e.get("id")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entities", entities);
        out.put("relations", relations.stream()
                .filter(r -> visible.contains(r.get("source_entity_id")) && visible.contains(r.get("target_entity_id"))).toList());
        return out;
    }

    /**
     * {@code GET /lineage/{type}/{id}}：对象 → 证据 → 关系断言（模型和版本）→ 转写段 → 原始素材（信源、采集时间）。
     * 研判结论展开它的依据对象。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> lineage(String type, String id) {
        Guard.dataOrg();
        Map<String, Object> obj = rows.object(type, id, false);
        if (obj == null) {
            throw GraphRows.notFound();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("object_type", type);
        out.put("object", obj);
        if ("assessment".equals(type)) {
            List<Map<String, Object>> basis = new ArrayList<>();
            for (Object o : (List<?>) obj.get("basis")) {
                Map<?, ?> ref = (Map<?, ?>) o;
                Map<String, Object> cur = rows.object(String.valueOf(ref.get("type")), String.valueOf(ref.get("id")), false);
                if (cur != null) {
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("object_type", ref.get("type"));
                    b.put("object", cur);
                    b.put("evidence", evidence(String.valueOf(ref.get("type")), String.valueOf(ref.get("id"))));
                    basis.add(b);
                }
            }
            out.put("basis", basis);
        } else {
            out.put("evidence", evidence(type, id));
        }
        if ("relation".equals(type)) {
            // 两端实体（坐标、识别码）：印证引擎据此找相关航迹（doc/航迹参与交叉印证设计.md 4.2）；看不到的一端为 null
            List<Map<String, Object>> ends = new ArrayList<>();
            for (String k : List.of("source_entity_id", "target_entity_id")) {
                ends.add(obj.get(k) == null ? null : rows.object("entity", String.valueOf(obj.get(k)), false));
            }
            out.put("endpoints", ends);
        }
        return out;
    }

    private List<Map<String, Object>> evidence(String type, String id) {
        String col = "relation".equals(type) ? "relation_id" : "entity_id";
        List<Map<String, Object>> list = jdbc.query("SELECT * FROM gr_evidence WHERE " + col + " = ? AND voided_at IS NULL ORDER BY captured_at LIMIT 200",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("source_family", rs.getString("source_family"));
                    m.put("captured_at", Sql.iso(rs, "captured_at"));
                    m.put("snippet", rs.getString("snippet"));
                    m.put("snippet_verified", rs.getObject("snippet_verified"));
                    m.put("method_tags", Sql.strings(rs, "method_tags"));
                    m.put("asset_id", rs.getString("asset_id"));
                    m.put("segment_id", rs.getString("segment_id"));
                    m.put("assertion_id", rs.getString("assertion_id"));
                    return m;
                }, id);
        for (Map<String, Object> e : list) {
            if (e.get("assertion_id") != null) {
                e.put("assertion", jdbc.query("SELECT * FROM da_assertion WHERE id = ?", (rs, i) -> assertion(rs),
                        e.get("assertion_id")).stream().findFirst().orElse(null));
            }
            if (e.get("segment_id") != null) {
                e.put("segment", jdbc.query("""
                        SELECT id, seq, start_ms, end_ms, text, translation, translation_lang, translations, model_name,
                               model_version, superseded_by
                        FROM da_segment WHERE id = ?""", (rs, i) -> {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("id", rs.getString("id"));
                    s.put("seq", rs.getInt("seq"));
                    s.put("start_ms", Sql.lng(rs, "start_ms"));
                    s.put("end_ms", Sql.lng(rs, "end_ms"));
                    s.put("text", rs.getString("text"));
                    s.put("translation", rs.getString("translation"));
                    s.put("translation_lang", rs.getString("translation_lang"));
                    s.put("translations", Sql.map(rs, "translations"));
                    s.put("model_name", rs.getString("model_name"));
                    s.put("model_version", rs.getString("model_version"));
                    s.put("superseded_by", rs.getString("superseded_by"));
                    return s;
                }, e.get("segment_id")).stream().findFirst().orElse(null));
            }
            e.put("asset", jdbc.query("SELECT * FROM da_asset WHERE id = ?", (rs, i) -> assetSummary(rs), e.get("asset_id"))
                    .stream().findFirst().orElse(null));
        }
        return list;
    }

    private static Map<String, Object> assertion(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("relation_type", rs.getString("relation_type"));
        m.put("snippet", rs.getString("snippet"));
        m.put("snippet_translated", rs.getString("snippet_translated"));
        m.put("snippet_verified", rs.getObject("snippet_verified"));
        m.put("method_tags", Sql.strings(rs, "method_tags"));
        m.put("snippet_start", rs.getObject("snippet_start"));
        m.put("snippet_end", rs.getObject("snippet_end"));
        m.put("confidence", Sql.dbl(rs, "confidence"));
        m.put("model_version", rs.getString("model_version"));
        m.put("task_id", rs.getString("task_id"));
        m.put("superseded_by", rs.getString("superseded_by"));
        return m;
    }

    private static Map<String, Object> assetSummary(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("source_type", rs.getString("source_type"));
        m.put("source_id", rs.getString("source_id"));
        m.put("source_ref", rs.getString("source_ref"));
        m.put("title", rs.getString("title"));
        m.put("captured_at", Sql.iso(rs, "captured_at"));
        m.put("classification", rs.getString("classification"));
        return m;
    }
}
