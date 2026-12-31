package com.basira.biz.fusionsession;

import com.basira.biz.client.UserForwarder;
import com.basira.biz.config.BizProperties;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.factcheck.FactCheckService;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * 融合研判工作台的会话（doc/融合研判工作台与AI研判摘要设计.md 3、4.1）。
 * <ul>
 *   <li>会话只圈定范围（种子实体、关系、素材，展开深度，过滤条件）和钉选的依据，不写图谱。</li>
 *   <li>读图谱、调用模型都以用户本人的令牌转发：数据服务按用户权限过滤，模型调用计入本组织配额。</li>
 *   <li>本组织成员都能查看；只有创建人能修改、归档。</li>
 * </ul>
 */
public class FusionSessionService {

    public static final String EDIT = "biz.fusion-session:edit";
    static final int MAX_SEED_ENTITIES = 50;
    static final int MAX_SEED_RELATIONS = 60;
    static final int MAX_SEED_ASSETS = 20;
    static final int MAX_PINNED = 80;
    static final int MAX_NOTES = 20_000;
    static final int MAX_EVIDENCE_RELATIONS = 400;
    static final int MAX_NODES = 500;
    static final Set<String> TIERS = Set.of("CANDIDATE", "TRUSTED");
    /** 范围内的航迹最多 20 条；送给 AI 的航迹摘要最多 10 条（设计 11.1）。 */
    static final int MAX_TRACKS = 20;
    static final int MAX_BRIEF_TRACKS = 10;
    /** 时间窗最长 72 小时；没有时间窗时用最近 24 小时。数据服务每次最多查 24 小时。 */
    static final Duration MAX_WINDOW = Duration.ofHours(72);
    static final Duration DEFAULT_WINDOW = Duration.ofHours(24);
    private static final Duration POINTS_CHUNK = Duration.ofHours(24);
    private static final java.util.regex.Pattern TRACK_KEY = java.util.regex.Pattern.compile("[A-Za-z0-9]{1,32}");
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(15);
    private static final Duration BRIEF_TIMEOUT = Duration.ofSeconds(125);

    private final UserForwarder forwarder;
    private final BizProperties props;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public FusionSessionService(UserForwarder forwarder, BizProperties props, JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.forwarder = forwarder;
        this.props = props;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 会话

    /** 本组织的会话，最近修改的在前；{@code mine} 只看自己的，{@code q} 按标题查找。 */
    public List<Map<String, Object>> list(boolean mine, String q, String status) {
        String st = status == null || status.isBlank() ? "OPEN" : status;
        if (!Set.of("OPEN", "ARCHIVED").contains(st)) {
            throw Json.bad("status");
        }
        List<Object> args = new ArrayList<>(List.of(st));
        String sql = "SELECT * FROM biz_fusion_session WHERE status = ?";
        if (mine) {
            sql += " AND owner_id = ?";
            args.add(ContextHolder.require().actorId());
        }
        if (q != null && !q.isBlank()) {
            sql += " AND title ILIKE ? ESCAPE '\\'";
            args.add("%" + Sql.likeEscape(q.strip()) + "%");
        }
        return jdbc.query(sql + " ORDER BY updated_at DESC LIMIT 100", (rs, i) -> row(rs, false), args.toArray());
    }

    /**
     * 新建：{@code title}、{@code seed: {entity_ids, relation_ids, asset_ids, tracks, window}}、{@code depth}（1–2）。
     * 素材换成其证据关联的实体和关系；关系的两端也作为种子实体；航迹按识别码（MMSI、ICAO24）找到的实体也作为种子。
     * 只有航迹、没有种子实体的会话是允许的（设计 11.1）。
     */
    public Map<String, Object> create(Map<String, Object> body) {
        BasiraContext ctx = ContextHolder.require();
        Map<String, Object> seed = Json.map(body, "seed", true);
        Set<String> entities = new LinkedHashSet<>(ids(seed.get("entity_ids"), "seed.entity_ids", MAX_SEED_ENTITIES));
        Set<String> relations = new LinkedHashSet<>(ids(seed.get("relation_ids"), "seed.relation_ids", MAX_SEED_RELATIONS));
        List<String> assets = ids(seed.get("asset_ids"), "seed.asset_ids", MAX_SEED_ASSETS);
        List<Map<String, Object>> tracks = tracks(seed.get("tracks"), "seed.tracks");
        Map<String, Object> window = window(seed.get("window"), "seed.window");
        entities.addAll(resolveTracks(tracks));
        if (!assets.isEmpty()) {
            Map<String, Object> g = map(call("POST", "/assets/graph-objects", Map.of("asset_ids", assets)));
            entities.addAll(strings(g.get("entity_ids")));
            strings(g.get("relation_ids")).stream().limit(MAX_SEED_RELATIONS).forEach(relations::add);
            assets = strings(g.get("asset_ids"));
        }
        for (String r : relations) {
            try {
                Map<String, Object> rel = map(call("GET", "/graph/relations/" + enc(r), null));
                entities.add(String.valueOf(rel.get("source_entity_id")));
                entities.add(String.valueOf(rel.get("target_entity_id")));
            } catch (FactCheckService.Downstream e) {
                // 不可见的关系不作为种子
            }
        }
        if (entities.isEmpty() && tracks.isEmpty()) {
            throw Json.bad("seed");
        }
        Map<String, Object> scope = new LinkedHashMap<>();
        scope.put("seed_entity_ids", entities.stream().limit(MAX_SEED_ENTITIES).toList());
        scope.put("seed_relation_ids", new ArrayList<>(relations));
        scope.put("asset_ids", assets);
        scope.put("depth", body.get("depth") == null ? 1 : Json.integer(body, "depth", 1, 2, true));
        scope.put("filters", filters(body.get("filters")));
        scope.put("tracks", tracks);
        if (window != null) {
            scope.put("window", window);
        }
        String id = Ids.next("FSN");
        String title = Json.text(body, "title", 200, false);
        java.sql.Timestamp now = Sql.ts(clock.instant());
        jdbc.update("""
                INSERT INTO biz_fusion_session (id, org_id, owner_id, title, scope, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", id, ctx.orgId(), ctx.actorId(), title == null ? "" : title, Sql.jsonb(scope), now, now);
        return get(id);
    }

    public Map<String, Object> get(String id) {
        return jdbc.query("SELECT * FROM biz_fusion_session WHERE id = ?", (rs, i) -> row(rs, true), id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
    }

    /**
     * 修改（创建人）：{@code expected_version} 必填；{@code title}、{@code scope}（{@code seed_entity_ids}、{@code depth}、
     * {@code filters}）、{@code pinned}（{@code [{type, id, version}]}）、{@code notes}、{@code add_assessment_id}。
     */
    public Map<String, Object> update(String id, Map<String, Object> body) {
        Map<String, Object> cur = owned(id);
        if (!"OPEN".equals(cur.get("status"))) {
            throw new BasiraException(BizErrors.STATE);
        }
        int expected = Json.expectedVersion(body);
        @SuppressWarnings("unchecked")
        Map<String, Object> scope = new LinkedHashMap<>((Map<String, Object>) cur.get("scope"));
        if (body.get("scope") != null) {
            Map<String, Object> s = Json.map(body, "scope", true);
            if (s.containsKey("seed_entity_ids")) {
                scope.put("seed_entity_ids", ids(s.get("seed_entity_ids"), "scope.seed_entity_ids", MAX_SEED_ENTITIES));
            }
            if (s.containsKey("tracks")) {
                List<Map<String, Object>> tracks = tracks(s.get("tracks"), "scope.tracks");
                // 新加入的航迹按识别码找实体，找到的加为种子
                Set<String> known = new HashSet<>();
                strings(map(cur.get("scope")).get("tracks") instanceof List<?> l ? l.stream().map(x -> map(x).get("track_key")).toList() : null)
                        .forEach(known::add);
                List<Map<String, Object>> added = tracks.stream().filter(t -> !known.contains(String.valueOf(t.get("track_key")))).toList();
                Set<String> seeds = new LinkedHashSet<>(strings(scope.get("seed_entity_ids")));
                seeds.addAll(resolveTracks(added));
                scope.put("seed_entity_ids", seeds.stream().limit(MAX_SEED_ENTITIES).toList());
                scope.put("tracks", tracks);
            }
            if (s.containsKey("window")) {
                Map<String, Object> w = window(s.get("window"), "scope.window");
                if (w == null) {
                    scope.remove("window");
                } else {
                    scope.put("window", w);
                }
            }
            if (strings(scope.get("seed_entity_ids")).isEmpty() && !(scope.get("tracks") instanceof List<?> t && !t.isEmpty())) {
                throw Json.bad("scope.seed_entity_ids");
            }
            if (s.containsKey("depth")) {
                scope.put("depth", Json.integer(s, "depth", 1, 2, true));
            }
            if (s.containsKey("filters")) {
                scope.put("filters", filters(s.get("filters")));
            }
        }
        Object pinned = cur.get("pinned");
        if (body.containsKey("pinned")) {
            pinned = pinned(body.get("pinned"));
        }
        String title = body.containsKey("title") ? Json.text(body, "title", 200, false) : (String) cur.get("title");
        String notes = body.containsKey("notes") ? Json.text(body, "notes", MAX_NOTES, false) : (String) cur.get("notes");
        @SuppressWarnings("unchecked")
        List<String> assessments = new ArrayList<>((List<String>) cur.get("assessment_ids"));
        if (body.get("add_assessment_id") != null) {
            String a = Json.text(body, "add_assessment_id", 40, true);
            if (!a.matches("[A-Za-z0-9_-]{1,40}")) {
                throw Json.bad("add_assessment_id");
            }
            if (!assessments.contains(a)) {
                assessments.add(a);
            }
        }
        int n = jdbc.update("""
                UPDATE biz_fusion_session SET title = ?, scope = ?, pinned = ?, notes = ?, assessment_ids = ?, version = version + 1,
                  updated_at = ? WHERE id = ? AND version = ?""", title == null ? "" : title, Sql.jsonb(scope), Sql.jsonb(pinned),
                notes == null ? "" : notes, Sql.array(assessments), Sql.ts(clock.instant()), id, expected);
        if (n == 0) {
            throw new BasiraException(BizErrors.VERSION_CONFLICT);
        }
        return get(id);
    }

    /** 归档或恢复（创建人）。 */
    public Map<String, Object> archive(String id, boolean archived) {
        owned(id);
        jdbc.update("UPDATE biz_fusion_session SET status = ?, version = version + 1, updated_at = ? WHERE id = ?",
                archived ? "ARCHIVED" : "OPEN", Sql.ts(clock.instant()), id);
        return get(id);
    }

    private Map<String, Object> owned(String id) {
        Map<String, Object> cur = get(id);
        if (!ContextHolder.require().actorId().equals(cur.get("owner_id"))) {
            throw new BasiraException(BizErrors.NOT_OWNER);
        }
        return cur;
    }

    // ---------------------------------------------------------------- 范围

    /**
     * 范围聚合（只读）：子图、关系的证据摘要（每条最多 3 条，优先不同信源族）、印证记录、钉选对象自钉选以来的变化。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> scope(String id) {
        Map<String, Object> s = get(id);
        Map<String, Object> graph = subgraph((Map<String, Object>) s.get("scope"));
        List<Map<String, Object>> graphNodes = (List<Map<String, Object>>) graph.get("nodes");
        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.get("edges");
        List<String> relationIds = edges.stream().map(e -> String.valueOf(e.get("id"))).limit(MAX_EVIDENCE_RELATIONS).toList();
        Map<String, Object> evidence = new LinkedHashMap<>();
        for (int i = 0; i < relationIds.size(); i += 200) {
            Map<String, Object> ev = map(call("POST", "/graph/evidence:query",
                    Map.of("relation_ids", relationIds.subList(i, Math.min(relationIds.size(), i + 200)), "per_object", 3)));
            evidence.putAll(map(ev.get("relations")));
        }
        Map<String, Object> out = new LinkedHashMap<>(graph);
        out.put("evidence", evidence);
        Map<String, Object> corr = corroborations(edges.stream().map(e -> String.valueOf(e.get("id"))).toList());
        out.put("corroborations", corr);
        out.put("changes", changes((List<Map<String, Object>>) s.get("pinned"), graphNodes, edges));
        out.put("tracks", trackList((Map<String, Object>) s.get("scope"), graphNodes, corr));
        return out;
    }

    /**
     * 范围内的航迹：会话直接带入的，再加上平台实体（船舶 MMSI、航空器 ICAO24）对应的，合计最多 20 条。
     * 直接带入的航迹若对应子图中的实体，记下 {@code entity_id}。
     */
    static List<Map<String, Object>> trackList(Map<String, Object> scope, List<Map<String, Object>> nodes) {
        return trackList(scope, nodes, Map.of());
    }

    /**
     * 同上，再加上范围内关系的印证计入的航迹（{@code source = corroboration}，带关系编号和航迹段时间，
     * doc/航迹参与交叉印证设计.md 第 5 章），排在会话直接带入的之后、实体对应的之前。
     */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> trackList(Map<String, Object> scope, List<Map<String, Object>> nodes, Map<String, Object> corr) {
        Map<String, Map<String, Object>> byKey = new LinkedHashMap<>();
        Map<String, Map<String, Object>> entityByKey = new LinkedHashMap<>();
        Set<Object> nodeIds = new HashSet<>();
        for (Map<String, Object> n : nodes) {
            nodeIds.add(n.get("id"));
            String[] k = trackOf(n);
            if (k != null) {
                entityByKey.putIfAbsent(k[0], n);
            }
        }
        if (scope.get("tracks") instanceof List<?> l) {
            for (Object o : l) {
                Map<String, Object> t = map(o);
                String key = String.valueOf(t.get("track_key"));
                Map<String, Object> m = new LinkedHashMap<>(t);
                Map<String, Object> e = entityByKey.get(key);
                if (e != null) {
                    m.put("entity_id", e.get("id"));
                    m.put("entity_link", "strong");
                } else if (!nodeIds.contains(t.get("entity_id"))) {
                    // 对应的实体不在子图中
                    m.put("entity_id", null);
                    m.remove("entity_link");
                }
                m.put("source", "scope");
                byKey.putIfAbsent(key, m);
            }
        }
        for (Map.Entry<String, Object> c : corr.entrySet()) {
            for (Map<String, Object> t : (List<Map<String, Object>>) map(c.getValue()).getOrDefault("tracks", List.of())) {
                String key = String.valueOf(t.get("track_key"));
                if (!Boolean.TRUE.equals(t.get("counted")) || byKey.containsKey(key) || byKey.size() >= MAX_TRACKS) {
                    continue;
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("track_key", key);
                m.put("kind", t.get("track_kind"));
                m.put("label", t.get("callsign"));
                Map<String, Object> e = entityByKey.get(key);
                if (e != null) {
                    m.put("entity_id", e.get("id"));
                    m.put("entity_link", "strong");
                }
                m.put("source", "corroboration");
                m.put("relation_id", c.getKey());
                m.put("segment", Map.of("from", t.get("segment_from"), "to", t.get("segment_to")));
                byKey.put(key, m);
            }
        }
        for (Map.Entry<String, Map<String, Object>> e : entityByKey.entrySet()) {
            if (byKey.size() >= MAX_TRACKS) {
                break;
            }
            if (byKey.containsKey(e.getKey())) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("track_key", e.getKey());
            m.put("kind", trackOf(e.getValue())[1]);
            m.put("label", e.getValue().get("label"));
            m.put("entity_id", e.getValue().get("id"));
            m.put("entity_link", "strong");
            m.put("source", "entity");
            byKey.put(e.getKey(), m);
        }
        return new ArrayList<>(byKey.values()).subList(0, Math.min(MAX_TRACKS, byKey.size()));
    }

    /** 实体对应的航迹键和类型（强对应，见 {@link com.basira.biz.track.TrackLinks}）。 */
    static String[] trackOf(Map<String, Object> entity) {
        com.basira.biz.track.TrackLinks.Link l = com.basira.biz.track.TrackLinks.strongOf(map(entity.get("identifiers")));
        return l == null ? null : new String[] {l.trackKey(), l.kind()};
    }

    /**
     * 航迹找实体：船舶 MMSI、航空器 ICAO24 为强对应；占位地址按地址加呼号核对；只有呼号相同为弱对应。
     * 结果记到航迹的 {@code entity_id}、{@code entity_link}；只返回强对应的实体（作为种子），弱对应不自动扩展子图。
     */
    private List<String> resolveTracks(List<Map<String, Object>> tracks) {
        Map<String, List<Map<String, Object>>> byKey = new LinkedHashMap<>();
        for (Map<String, Object> t : tracks) {
            for (String k : com.basira.biz.track.TrackLinks.resolveKeys(String.valueOf(t.get("track_key")), String.valueOf(t.get("kind")),
                    t.get("label") instanceof String l ? l : null)) {
                byKey.computeIfAbsent(k, x -> new ArrayList<>()).add(t);
            }
        }
        if (byKey.isEmpty()) {
            return List.of();
        }
        StringBuilder q = new StringBuilder("/graph/resolve?");
        byKey.keySet().forEach(k -> q.append("keys=").append(enc(k)).append('&'));
        Object found;
        try {
            found = call("GET", q.substring(0, q.length() - 1), null);
        } catch (FactCheckService.Downstream e) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        if (found instanceof List<?> l) {
            for (Object o : l) {
                Map<String, Object> r = map(o);
                if (!Boolean.TRUE.equals(r.get("identifier_match"))) {
                    continue;
                }
                Map<String, Object> e = map(r.get("entity"));
                if (!(e.get("id") instanceof String id)) {
                    continue;
                }
                for (String k : strings(r.get("matched_keys"))) {
                    for (Map<String, Object> t : byKey.getOrDefault(k, List.of())) {
                        String strength = com.basira.biz.track.TrackLinks.strength(String.valueOf(t.get("track_key")),
                                String.valueOf(t.get("kind")), t.get("label") instanceof String lb ? lb : null, map(e.get("identifiers")));
                        if (strength == null || (t.get("entity_id") != null && !"weak".equals(t.get("entity_link")))) {
                            continue;
                        }
                        if ("weak".equals(t.get("entity_link")) && !com.basira.biz.track.TrackLinks.STRONG.equals(strength)) {
                            continue;
                        }
                        t.put("entity_id", id);
                        t.put("entity_link", strength);
                        if (com.basira.biz.track.TrackLinks.STRONG.equals(strength)) {
                            out.add(id);
                        }
                    }
                }
            }
        }
        return out;
    }

    /** 时间窗内各航迹的摘要（最多 10 条），按 24 小时分段读取航迹点。读不到的航迹记为 0 个点。 */
    private List<Map<String, Object>> trackSummaries(List<Map<String, Object>> tracks, Instant from, Instant to) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : tracks.stream().limit(MAX_BRIEF_TRACKS).toList()) {
            List<Map<String, Object>> points = new ArrayList<>();
            for (Instant a = from; a.isBefore(to); a = a.plus(POINTS_CHUNK)) {
                Instant b = a.plus(POINTS_CHUNK).isAfter(to) ? to : a.plus(POINTS_CHUNK);
                try {
                    Object r = map(call("GET", "/tracks/" + enc(String.valueOf(t.get("track_key"))) + "/points?from=" + enc(a.toString())
                            + "&to=" + enc(b.toString()), null)).get("points");
                    if (r instanceof List<?> l) {
                        l.forEach(p -> points.add(map(p)));
                    }
                } catch (FactCheckService.Downstream e) {
                    // 读不到的时间段跳过
                }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", t.get("track_key"));
            m.put("kind", t.get("kind"));
            m.put("label", t.get("label"));
            m.put("entity_id", t.get("entity_id"));
            m.put("from", from.toString());
            m.put("to", to.toString());
            m.put("summary", TrackSummary.of(points));
            out.add(m);
        }
        return out;
    }

    private static List<Map<String, Object>> tracks(Object v, String field) {
        if (v == null) {
            return new ArrayList<>();
        }
        if (!(v instanceof List<?> l) || l.size() > MAX_TRACKS) {
            throw Json.bad(field);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("track_key") instanceof String k) || !TRACK_KEY.matcher(k).matches()
                    || !(m.get("kind") instanceof String kind) || !Set.of("AIR", "VESSEL").contains(kind)
                    || m.get("label") != null && !(m.get("label") instanceof String)
                    || m.get("entity_id") != null && !(m.get("entity_id") instanceof String e && e.matches("[A-Za-z0-9_-]{1,40}"))) {
                throw Json.bad(field);
            }
            String key = "AIR".equals(kind) ? k.toLowerCase(java.util.Locale.ROOT) : k;
            if (seen.add(key)) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("track_key", key);
                t.put("kind", kind);
                String label = m.get("label") == null ? null : ((String) m.get("label")).strip();
                t.put("label", label == null || label.isEmpty() ? null : label.substring(0, Math.min(100, label.length())));
                t.put("entity_id", m.get("entity_id"));
                if (m.get("entity_id") != null && ("strong".equals(m.get("entity_link")) || "weak".equals(m.get("entity_link")))) {
                    t.put("entity_link", m.get("entity_link"));
                }
                out.add(t);
            }
        }
        return out;
    }

    /** 时间窗 {@code {from, to}}：ISO 时间，to 晚于 from，跨度不超过 72 小时；null 表示不设。 */
    static Map<String, Object> window(Object v, String field) {
        if (v == null) {
            return null;
        }
        if (!(v instanceof Map<?, ?> m) || !(m.get("from") instanceof String f) || !(m.get("to") instanceof String t)) {
            throw Json.bad(field);
        }
        try {
            Instant from = Instant.parse(f);
            Instant to = Instant.parse(t);
            if (!to.isAfter(from) || Duration.between(from, to).compareTo(MAX_WINDOW) > 0) {
                throw Json.bad(field);
            }
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("from", from.toString());
            w.put("to", to.toString());
            return w;
        } catch (DateTimeParseException e) {
            throw Json.bad(field);
        }
    }

    private Map<String, Object> subgraph(Map<String, Object> scope) {
        if (strings(scope.get("seed_entity_ids")).isEmpty()) {
            // 只有航迹的会话：子图为空
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("nodes", new ArrayList<>());
            empty.put("edges", new ArrayList<>());
            empty.put("truncated", false);
            return empty;
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("seed_ids", scope.get("seed_entity_ids"));
        req.put("depth", scope.getOrDefault("depth", 1));
        req.put("max_nodes", MAX_NODES);
        if (scope.get("filters") instanceof Map<?, ?> f) {
            f.forEach((k, v) -> {
                if (v != null) {
                    req.put(String.valueOf(k), v);
                }
            });
        }
        return map(call("POST", "/graph/subgraph", req));
    }

    /** 本组织的印证记录（关系 ID → 强度、得分、各维度、缺失维度、建议可信度、引用的航迹）。 */
    @SuppressWarnings("unchecked")
    Map<String, Object> corroborations(List<String> relationIds) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (relationIds.isEmpty()) {
            return out;
        }
        jdbc.query("""
                SELECT object_id, strength, weighted_score, dimensions, missing_dimensions, suggested_credibility, updated_at
                FROM biz_corroboration WHERE object_type = 'relation' AND object_id = ANY (?)""", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("relation_id", rs.getString("object_id"));
            m.put("strength", rs.getString("strength"));
            m.put("weighted_score", rs.getDouble("weighted_score"));
            m.put("dimensions", Sql.map(rs, "dimensions"));
            m.put("missing", Sql.strings(rs, "missing_dimensions"));
            m.put("suggested_credibility", rs.getString("suggested_credibility"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            m.put("tracks", new ArrayList<Map<String, Object>>());
            out.put(rs.getString("object_id"), m);
        }, (Object) Sql.array(relationIds));
        // 印证引用的航迹（当前版本）：计入的在前
        jdbc.query("""
                SELECT c.object_id, t.track_key, t.track_kind, t.callsign, t.counted, t.anchors, t.closest_km, t.closest_at, t.features,
                       t.methods, t.segment_from, t.segment_to, t.note
                FROM biz_corroboration c JOIN biz_corroboration_track t ON t.corroboration_id = c.id AND t.record_version = c.version
                WHERE c.object_type = 'relation' AND c.object_id = ANY (?) ORDER BY t.counted DESC, t.closest_km NULLS LAST""", rs -> {
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("track_key", rs.getString("track_key"));
            t.put("track_kind", rs.getString("track_kind"));
            t.put("callsign", rs.getString("callsign"));
            t.put("counted", rs.getBoolean("counted"));
            t.put("anchors", Sql.strings(rs, "anchors"));
            t.put("closest_km", rs.getObject("closest_km"));
            t.put("closest_at", Sql.iso(rs, "closest_at"));
            t.put("features", Sql.strings(rs, "features"));
            t.put("methods", Sql.strings(rs, "methods"));
            t.put("segment_from", Sql.iso(rs, "segment_from"));
            t.put("segment_to", Sql.iso(rs, "segment_to"));
            t.put("note", rs.getString("note"));
            ((List<Map<String, Object>>) map(out.get(rs.getString("object_id"))).get("tracks")).add(t);
        }, (Object) Sql.array(relationIds));
        return out;
    }

    /** 钉选对象的版本变化：不在子图中的单独读取；读不到的记为 gone。 */
    private List<Map<String, Object>> changes(List<Map<String, Object>> pinned, List<Map<String, Object>> nodes,
                                              List<Map<String, Object>> edges) {
        Map<String, Map<String, Object>> current = new LinkedHashMap<>();
        nodes.forEach(n -> current.put("entity:" + n.get("id"), n));
        edges.forEach(e -> current.put("relation:" + e.get("id"), e));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : pinned) {
            String key = p.get("type") + ":" + p.get("id");
            Map<String, Object> now = current.get(key);
            if (now == null) {
                try {
                    now = map(call("GET", "/graph/" + ("relation".equals(p.get("type")) ? "relations/" : "entities/") + enc(String.valueOf(p.get("id"))), null));
                } catch (FactCheckService.Downstream e) {
                    now = null;
                }
            }
            Object was = p.get("version");
            Object is = now == null ? null : now.get("version");
            if (now == null || "merged".equals(now.get("state")) || (was != null && is != null && !was.toString().equals(is.toString()))) {
                Map<String, Object> c = new LinkedHashMap<>();
                c.put("type", p.get("type"));
                c.put("id", p.get("id"));
                c.put("from_version", was);
                c.put("to_version", is);
                c.put("state", now == null ? "gone" : now.get("state"));
                out.add(c);
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- AI 研判

    /**
     * 生成 AI 研判（SSE）：按范围和钉选选出对象（2.3），附上印证记录，以用户令牌转发到模型引擎 {@code /v1/brief}；
     * 转发时读取 {@code done} 事件，把结果记入本会话的研判历史。{@code mode}：brief / followup（带 {@code question}）。
     */
    @SuppressWarnings("unchecked")
    public ResponseEntity<StreamingResponseBody> brief(String id, Map<String, Object> body) {
        Map<String, Object> s = get(id);
        if (!"OPEN".equals(s.get("status"))) {
            throw new BasiraException(BizErrors.STATE);
        }
        String mode = body.get("mode") == null ? "brief" : String.valueOf(body.get("mode"));
        if (!Set.of("brief", "followup").contains(mode)) {
            throw Json.bad("mode");
        }
        String question = "followup".equals(mode) ? Json.text(body, "question", 2000, true) : null;
        Map<String, Object> scope = (Map<String, Object>) s.get("scope");
        Map<String, Object> graph = subgraph(scope);
        List<Map<String, Object>> edges = (List<Map<String, Object>>) graph.get("edges");
        Set<String> nodes = new LinkedHashSet<>();
        ((List<Map<String, Object>>) graph.get("nodes")).forEach(n -> nodes.add(String.valueOf(n.get("id"))));
        Map<String, Object> corr = corroborations(edges.stream().map(e -> String.valueOf(e.get("id"))).toList());
        Map<String, String> strength = new LinkedHashMap<>();
        corr.forEach((k, v) -> strength.put(k, String.valueOf(((Map<String, Object>) v).get("strength"))));
        edges.forEach(e -> strength.putIfAbsent(String.valueOf(e.get("id")), (String) e.get("corroboration_strength")));
        BriefObjects.Picked picked = BriefObjects.pick(new LinkedHashSet<>(strings(scope.get("seed_entity_ids"))),
                (List<Map<String, Object>>) s.get("pinned"), edges, strength, nodes);
        List<Map<String, Object>> tracks = trackList(scope, (List<Map<String, Object>>) graph.get("nodes"), corr);
        if (picked.objects().isEmpty() && tracks.isEmpty()) {
            throw Json.bad("scope");
        }
        // 时间窗：请求中的（界面当前的）优先，其次会话的，否则最近 24 小时
        Map<String, Object> w = window(body.get("window"), "window");
        if (w == null && scope.get("window") instanceof Map<?, ?> sw) {
            w = map(sw);
        }
        Instant to = w == null ? clock.instant() : Instant.parse(String.valueOf(w.get("to")));
        Instant from = w == null ? to.minus(DEFAULT_WINDOW) : Instant.parse(String.valueOf(w.get("from")));
        List<Map<String, Object>> summaries = tracks.isEmpty() ? List.of() : trackSummaries(tracks, from, to);
        Set<String> chosen = new HashSet<>();
        picked.objects().stream().filter(o -> "relation".equals(o.get("type"))).forEach(o -> chosen.add((String) o.get("id")));
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("mode", mode);
        if (question != null) {
            req.put("question", question);
        }
        if (body.get("language") instanceof String l && l.matches("[a-z]{2}")) {
            req.put("language", l);
        }
        req.put("session_id", id);
        req.put("objects", picked.objects());
        req.put("tracks", summaries);
        req.put("corroborations", corr.entrySet().stream().filter(e -> chosen.contains(e.getKey())).map(Map.Entry::getValue).toList());

        BasiraContext ctx = ContextHolder.require();
        int objectCount = picked.objects().size() + summaries.size();
        int scopeVersion = ((Number) s.get("version")).intValue();
        return forwarder.stream(props.getModelUri(), "/v1/brief", bytes(req), BRIEF_TIMEOUT, (event, data) -> {
            if ("done".equals(event)) {
                ContextHolder.runWith(ctx, () -> saveBrief(ctx, id, mode, question, data, objectCount, scopeVersion));
            }
        });
    }

    private void saveBrief(BasiraContext ctx, String sessionId, String mode, String question, String data, int objectCount, int scopeVersion) {
        Map<String, Object> done = read(data, new TypeReference<>() { });
        String turnId = done.get("turn_id") instanceof String t && t.matches("[A-Za-z0-9_-]{1,40}") ? t : Ids.next("FSB");
        jdbc.update("""
                INSERT INTO biz_fusion_brief (id, org_id, session_id, account_id, mode, question, status, result, object_count, scope_version, at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (id) DO NOTHING""", turnId, ctx.orgId(), sessionId, ctx.actorId(), mode,
                question, String.valueOf(done.getOrDefault("status", "OK")), Sql.jsonb(done), objectCount, scopeVersion,
                Sql.ts(clock.instant()));
    }

    /** 本会话的研判历史（最近 20 次，新的在前）。 */
    public List<Map<String, Object>> briefs(String id) {
        get(id);
        return jdbc.query("SELECT * FROM biz_fusion_brief WHERE session_id = ? ORDER BY at DESC LIMIT 20", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("account_id", rs.getString("account_id"));
            m.put("mode", rs.getString("mode"));
            m.put("question", rs.getString("question"));
            m.put("status", rs.getString("status"));
            m.put("result", Sql.map(rs, "result"));
            m.put("object_count", rs.getInt("object_count"));
            m.put("scope_version", rs.getInt("scope_version"));
            m.put("at", Sql.iso(rs, "at"));
            return m;
        }, id);
    }

    // ---------------------------------------------------------------- 疑似重复

    /**
     * 疑似重复的结论（4.3）：本组织未终结的结论中，依据与本次依据（{@code basis}，默认是钉选的对象）重叠至少一半的，按重叠度排序，最多 5 条。
     */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> similar(String id, List<String> basis) {
        Map<String, Object> s = get(id);
        List<String> refs = basis == null || basis.isEmpty()
                ? ((List<Map<String, Object>>) s.get("pinned")).stream().map(p -> p.get("type") + ":" + p.get("id")).toList()
                : basis;
        if (refs.size() > 100 || refs.stream().anyMatch(r -> !r.matches("(entity|relation):[A-Za-z0-9_-]{1,40}"))) {
            throw Json.bad("basis");
        }
        if (refs.isEmpty()) {
            return List.of();
        }
        StringBuilder q = new StringBuilder("/assessments?states=pending_confirmation&states=analyst_confirmed&states=verified");
        refs.forEach(r -> q.append("&basis_any=").append(enc(r)));
        Set<String> mine = new HashSet<>(refs);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : (List<?>) call("GET", q.toString(), null)) {
            Map<String, Object> a = map(o);
            Set<String> theirs = new HashSet<>();
            for (Object b : (List<?>) a.getOrDefault("basis", List.of())) {
                Map<String, Object> ref = map(b);
                theirs.add(ref.get("type") + ":" + ref.get("id"));
            }
            theirs.retainAll(mine);
            double overlap = (double) theirs.size() / mine.size();
            if (overlap >= 0.5) {
                Map<String, Object> m = new LinkedHashMap<>(a);
                m.put("overlap", Math.round(overlap * 100) / 100.0);
                out.add(m);
            }
        }
        out.sort((x, y) -> Double.compare((Double) y.get("overlap"), (Double) x.get("overlap")));
        return out.stream().limit(5).toList();
    }

    // ---------------------------------------------------------------- 工具

    private Map<String, Object> row(ResultSet rs, boolean full) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("owner_id", rs.getString("owner_id"));
        m.put("title", rs.getString("title"));
        m.put("scope", Sql.map(rs, "scope"));
        m.put("pinned", Sql.list(rs, "pinned"));
        if (full) {
            m.put("notes", rs.getString("notes"));
        }
        m.put("assessment_ids", Sql.strings(rs, "assessment_ids"));
        m.put("status", rs.getString("status"));
        m.put("version", rs.getInt("version"));
        m.put("created_at", Sql.iso(rs, "created_at"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        m.put("editable", rs.getString("owner_id").equals(ContextHolder.require().actorId()));
        return m;
    }

    private static Map<String, Object> filters(Object v) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (v == null) {
            return out;
        }
        if (!(v instanceof Map<?, ?> f)) {
            throw Json.bad("filters");
        }
        if (f.get("tier") != null) {
            if (!(f.get("tier") instanceof String t) || !TIERS.contains(t)) {
                throw Json.bad("filters.tier");
            }
            out.put("tier", t);
        }
        if (f.get("relation_types") != null) {
            out.put("relation_types", Json.strings(f.get("relation_types"), "filters.relation_types", 50, 64));
        }
        for (String k : List.of("from", "to")) {
            if (f.get(k) != null) {
                if (!(f.get(k) instanceof String t) || !t.matches("\\d{4}-\\d{2}-\\d{2}T[0-9:.]+Z")) {
                    throw Json.bad("filters." + k);
                }
                out.put(k, t);
            }
        }
        return out;
    }

    private static List<Map<String, Object>> pinned(Object v) {
        if (!(v instanceof List<?> l) || l.size() > MAX_PINNED) {
            throw Json.bad("pinned");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("type") instanceof String t) || !Set.of("entity", "relation").contains(t)
                    || !(m.get("id") instanceof String id) || !id.matches("[A-Za-z0-9_-]{1,40}")
                    || m.get("version") != null && !(m.get("version") instanceof Number)) {
                throw Json.bad("pinned");
            }
            if (seen.add(t + ":" + id)) {
                Map<String, Object> p = new LinkedHashMap<>();
                p.put("type", t);
                p.put("id", id);
                p.put("version", m.get("version") == null ? null : ((Number) m.get("version")).intValue());
                out.add(p);
            }
        }
        return out;
    }

    private static List<String> ids(Object v, String field, int max) {
        if (v == null) {
            return List.of();
        }
        List<String> l = Json.strings(v, field, max, 40);
        if (l.stream().anyMatch(x -> !x.matches("[A-Za-z0-9_-]{1,40}"))) {
            throw Json.bad(field);
        }
        return l.stream().distinct().toList();
    }

    private Object call(String method, String pathAndQuery, Object body) {
        ResponseEntity<byte[]> r = forwarder.send(props.getDataUri(), method, pathAndQuery, body == null ? null : bytes(body), READ_TIMEOUT);
        if (!r.getStatusCode().is2xxSuccessful()) {
            throw new FactCheckService.Downstream(r);
        }
        Map<String, Object> env = read(new String(r.getBody(), StandardCharsets.UTF_8), new TypeReference<>() { });
        return env.get("data");
    }

    private byte[] bytes(Object o) {
        try {
            return json.writeValueAsBytes(o);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T read(String s, TypeReference<T> t) {
        try {
            return json.readValue(s, t);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    private static List<String> strings(Object o) {
        return o instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
