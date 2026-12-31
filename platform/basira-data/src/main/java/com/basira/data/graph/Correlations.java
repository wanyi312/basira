package com.basira.data.graph;

import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 情报关联推荐（doc/情报关联推荐设计.md）：把可能在说同一件事的情报归成组。
 * 两两打分（共同实体按出现频率加权的重叠系数、共同关系、时间接近、来源不同），达到阈值的按得分从高到低合并，每组最多 6 条。
 * 只看调用者能看到的素材、证据和图谱对象（行级安全）。
 */
public class Correlations {

    /** 指定素材时最多这么多条（情报库当前结果）。 */
    static final int MAX_CANDIDATES = 50;
    /** 不指定素材时取最近这么多条（验证服务器上近 72 小时约 230 条；两两比较 4.5 万对，在内存中完成）。 */
    static final int MAX_RECENT = 300;
    static final int MAX_GROUP = 6;
    static final int MAX_GROUPS = 10;
    static final double THRESHOLD = 0.5;
    static final double TIME_WINDOW_HOURS = 48;
    /** 只靠一个共同实体连边时，该实体最多出现在这么多条候选中（少见实体）。 */
    static final int RARE_DF = 3;

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public Correlations(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** 一条候选情报：素材信息和它的实体键、关系。 */
    record Item(String id, String title, String sourceType, String sourceId, Instant capturedAt, String orgId, Set<String> entities, Set<String> relations) {
    }

    record Edge(int a, int b, double score) {
    }

    /** 请求字段不合法。 */
    public static RuntimeException bad(String field) {
        return GraphService.bad(field);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> correlate(List<String> assetIds, Integer hours) {
        return correlate(assetIds, hours, null);
    }

    /** @param sourceTypes 不指定素材时只取这些来源类型（媒体信源页的“跨平台同发现”只看新闻） */
    @Transactional(readOnly = true)
    public Map<String, Object> correlate(List<String> assetIds, Integer hours, List<String> sourceTypes) {
        Guard.dataOrg();
        if (assetIds != null && assetIds.size() > MAX_CANDIDATES) {
            throw GraphService.bad("asset_ids");
        }
        int h = hours == null ? 72 : hours;
        if (h < 1 || h > 168) {
            throw GraphService.bad("hours");
        }
        Run run = new Run();
        if (sourceTypes != null && sourceTypes.size() > 20) {
            throw GraphService.bad("source_types");
        }
        List<Item> items = run.candidates(assetIds, h, sourceTypes);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("analyzed", items.size());
        if (assetIds == null || assetIds.isEmpty()) {
            out.put("from", clock.instant().minus(Duration.ofHours(h)).toString());
            // 超出上限：只分析了最近的 MAX_RECENT 条，返回实际覆盖的起始时间
            boolean truncated = items.size() >= MAX_RECENT;
            out.put("truncated", truncated);
            if (truncated) {
                out.put("covered_from", items.stream().map(Item::capturedAt).min(Instant::compareTo).orElseThrow().toString());
            }
        }
        out.put("groups", items.size() < 2 ? List.of() : run.groups(items));
        return out;
    }

    /**
     * 同一事件的其他报道（跨平台同发现）：采集时间前后 {@code hours} 小时内、与这条素材达到关联阈值的素材，以及报道它的平台。
     * 业务服务融合时据此给内容规则提供 {@code platform_count}；媒体信源页的文章详情据此列出其他媒体的报道。
     */
    @Transactional(readOnly = true)
    public Map<String, Object> sameEvent(String assetId, Integer hours) {
        Guard.dataOrg();
        int h = hours == null ? 48 : hours;
        if (h < 1 || h > 168) {
            throw GraphService.bad("hours");
        }
        List<Instant> at = jdbc.query("SELECT captured_at FROM da_asset WHERE id = ?", (rs, i) -> Sql.instant(rs, "captured_at"), assetId);
        if (at.isEmpty()) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.data.domain.DataErrors.ASSET_NOT_FOUND);
        }
        Instant t = at.get(0);
        // 候选：时间上离这条素材最近的 MAX_RECENT 条有证据的素材（含它自己）
        List<String> ids = new ArrayList<>(jdbc.queryForList("""
                SELECT a.id FROM da_asset a
                WHERE a.captured_at BETWEEN ? AND ? AND a.id <> ? AND a.status IN ('STORED', 'PROCESSING', 'PROCESSED')
                  AND EXISTS (SELECT 1 FROM gr_evidence e WHERE e.asset_id = a.id AND e.voided_at IS NULL)
                ORDER BY abs(extract(epoch FROM a.captured_at - ?::timestamptz)), a.id LIMIT ?""", String.class,
                Sql.ts(t.minus(Duration.ofHours(h))), Sql.ts(t.plus(Duration.ofHours(h))), assetId, Sql.ts(t), MAX_RECENT - 1));
        ids.add(0, assetId);
        Run run = new Run();
        List<Item> items = run.candidates(ids, h, null);
        Item self = items.stream().filter(x -> x.id().equals(assetId)).findFirst().orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asset_id", assetId);
        out.put("hours", h);
        List<Item> members = new ArrayList<>();
        List<Map<String, Object>> reports = new ArrayList<>();
        if (self != null) {
            members.add(self);
            Map<String, Integer> df = df(items);
            Map<String, Double> idf = idf(df, items.size());
            double selfMass = mass(self, idf);
            for (Item it : items) {
                if (it == self) {
                    continue;
                }
                Double sc = score(self, it, selfMass, mass(it, idf), idf, df);
                if (sc == null || sc < THRESHOLD) {
                    continue;
                }
                members.add(it);
                Set<String> shared = new HashSet<>(self.entities());
                shared.retainAll(it.entities());
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", it.id());
                m.put("title", it.title());
                m.put("source_type", it.sourceType());
                m.put("source_id", it.sourceId());
                m.put("captured_at", it.capturedAt().toString());
                m.put("org_id", it.orgId());
                m.put("score", (int) Math.round(Math.min(1, sc) * 100));
                m.put("shared_entities", shared.stream().sorted(Comparator.comparing((String k) -> -idf.get(k)).thenComparing(k -> k))
                        .limit(5).map(run::labelOf).toList());
                reports.add(m);
            }
        }
        reports.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("captured_at")).thenComparing(m -> (String) m.get("id")));
        List<Map<String, Object>> platforms = platforms(members);
        out.put("platform_count", platforms.size());
        out.put("platforms", platforms);
        out.put("reports", reports.size() > 20 ? reports.subList(0, 20) : reports);
        out.put("report_count", reports.size());
        return out;
    }

    /** 一次计算：用到的实体（ID → {类型, 名称, 状态, 合并到, 公共实体}）和关系（ID → {类型, 主体, 客体}）。 */
    private final class Run {
        private final Map<String, String[]> entityInfo = new HashMap<>();
        private final Map<String, String[]> relationInfo = new HashMap<>();

        private List<Item> candidates(List<String> assetIds, int hours, List<String> sourceTypes) {
            List<Object[]> rows;
            if (assetIds != null && !assetIds.isEmpty()) {
                rows = jdbc.query("SELECT id, title, source_type, captured_at, org_id, source_id FROM da_asset WHERE id = ANY (?)",
                        Correlations::row, (Object) assetIds.toArray(String[]::new));
            } else {
                boolean typed = sourceTypes != null && !sourceTypes.isEmpty();
                List<Object> args = new ArrayList<>();
                args.add(Sql.ts(clock.instant().minus(Duration.ofHours(hours))));
                if (typed) {
                    args.add(sourceTypes.toArray(String[]::new));
                }
                args.add(MAX_RECENT);
                rows = jdbc.query("SELECT a.id, a.title, a.source_type, a.captured_at, a.org_id, a.source_id FROM da_asset a"
                        + " WHERE a.captured_at >= ? AND a.status IN ('STORED', 'PROCESSING', 'PROCESSED')"
                        + (typed ? " AND a.source_type = ANY (?)" : "")
                        + " AND EXISTS (SELECT 1 FROM gr_evidence e WHERE e.asset_id = a.id AND e.voided_at IS NULL)"
                        + " ORDER BY a.captured_at DESC, a.id DESC LIMIT ?", Correlations::row, args.toArray());
            }
            if (rows.isEmpty()) {
                return List.of();
            }
            String[] ids = rows.stream().map(r -> (String) r[0]).toArray(String[]::new);
            // 证据：直接指向的实体、所在的关系
            Map<String, Set<String>> entityIds = new HashMap<>();
            Map<String, Set<String>> relationIds = new HashMap<>();
            jdbc.query("SELECT asset_id, entity_id, relation_id FROM gr_evidence WHERE asset_id = ANY (?) AND voided_at IS NULL", rs -> {
                String a = rs.getString(1);
                if (rs.getString(2) != null) {
                    entityIds.computeIfAbsent(a, k -> new HashSet<>()).add(rs.getString(2));
                }
                if (rs.getString(3) != null) {
                    relationIds.computeIfAbsent(a, k -> new HashSet<>()).add(rs.getString(3));
                }
            }, (Object) ids);
            // 关系（否认、撤销的不算）及其两端实体
            Set<String> allRel = new HashSet<>();
            relationIds.values().forEach(allRel::addAll);
            Map<String, String[]> rels = new HashMap<>();
            if (!allRel.isEmpty()) {
                jdbc.query("SELECT id, type, source_entity_id, target_entity_id FROM gr_relation WHERE id = ANY (?) AND state NOT IN ('denied', 'revoked')",
                        rs -> {
                            rels.put(rs.getString(1), new String[] {rs.getString(2), rs.getString(3), rs.getString(4)});
                        }, (Object) allRel.toArray(String[]::new));
            }
            Set<String> allEnt = new HashSet<>();
            entityIds.values().forEach(allEnt::addAll);
            rels.values().forEach(r -> {
                allEnt.add(r[1]);
                allEnt.add(r[2]);
            });
            loadEntities(allEnt);
            List<Item> items = new ArrayList<>();
            for (Object[] r : rows) {
                String id = (String) r[0];
                Set<String> keys = new LinkedHashSet<>();
                for (String e : entityIds.getOrDefault(id, Set.of())) {
                    addKey(keys, e);
                }
                Set<String> rs = new LinkedHashSet<>();
                for (String rel : relationIds.getOrDefault(id, Set.of())) {
                    String[] x = rels.get(rel);
                    if (x != null) {
                        rs.add(rel);
                        addKey(keys, x[1]);
                        addKey(keys, x[2]);
                    }
                }
                items.add(new Item(id, (String) r[1], (String) r[2], (String) r[5], (Instant) r[3], (String) r[4], keys, rs));
            }
            relationInfo.putAll(rels);
            return items;
        }

        private void loadEntities(Collection<String> ids) {
            Set<String> want = new HashSet<>(ids);
            for (int round = 0; round < 4 && !want.isEmpty(); round++) {
                Set<String> next = new HashSet<>();
                jdbc.query("SELECT id, type, label, state, merged_into, public_entity_id FROM gr_entity WHERE id = ANY (?)", rs -> {
                    String[] e = {rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)};
                    entityInfo.put(rs.getString(1), e);
                    if (e[3] != null && !entityInfo.containsKey(e[3])) {
                        next.add(e[3]);
                    }
                    if (e[4] != null && !entityInfo.containsKey(e[4])) {
                        next.add(e[4]);
                    }
                }, (Object) want.toArray(String[]::new));
                want = next;
            }
        }

        /** 实体键：已合并的取合并后的实体；关联了公共实体的取公共实体（组织的音频与公共新闻能对上）。看不到或已否认的不计。 */
        private void addKey(Set<String> keys, String entityId) {
            String id = entityId;
            for (int i = 0; i < 5; i++) {
                String[] e = entityInfo.get(id);
                if (e == null) {
                    return;
                }
                if ("merged".equals(e[2]) && e[3] != null) {
                    id = e[3];
                    continue;
                }
                if ("denied".equals(e[2])) {
                    return;
                }
                if (e[4] != null && entityInfo.containsKey(e[4])) {
                    String[] p = entityInfo.get(e[4]);
                    if ("merged".equals(p[2]) && p[3] != null) {
                        id = p[3];
                        continue;
                    }
                    keys.add(e[4]);
                    return;
                }
                keys.add(id);
                return;
            }
        }

        private List<Map<String, Object>> groups(List<Item> items) {
            int n = items.size();
            Map<String, Integer> df = df(items);
            Map<String, Double> idf = idf(df, n);
            double[] mass = new double[n];
            for (int i = 0; i < n; i++) {
                mass[i] = mass(items.get(i), idf);
            }
            List<Edge> edges = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                for (int j = i + 1; j < n; j++) {
                    Double s = score(items.get(i), items.get(j), mass[i], mass[j], idf, df);
                    if (s != null && s >= THRESHOLD) {
                        edges.add(new Edge(i, j, s));
                    }
                }
            }
            edges.sort(Comparator.comparingDouble(Edge::score).reversed());
            // 按得分从高到低合并，每组最多 MAX_GROUP 条
            int[] parent = new int[n];
            int[] size = new int[n];
            for (int i = 0; i < n; i++) {
                parent[i] = i;
                size[i] = 1;
            }
            Map<Integer, List<Double>> used = new HashMap<>();
            for (Edge e : edges) {
                int a = find(parent, e.a());
                int b = find(parent, e.b());
                if (a == b) {
                    used.get(a).add(e.score());
                    continue;
                }
                if (size[a] + size[b] > MAX_GROUP) {
                    continue;
                }
                parent[b] = a;
                size[a] += size[b];
                List<Double> s = used.computeIfAbsent(a, k -> new ArrayList<>());
                s.addAll(used.getOrDefault(b, List.of()));
                used.remove(b);
                s.add(e.score());
            }
            Map<Integer, List<Item>> members = new LinkedHashMap<>();
            for (int i = 0; i < n; i++) {
                members.computeIfAbsent(find(parent, i), k -> new ArrayList<>()).add(items.get(i));
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map.Entry<Integer, List<Item>> g : members.entrySet()) {
                if (g.getValue().size() < 2) {
                    continue;
                }
                double avg = used.get(g.getKey()).stream().mapToDouble(Double::doubleValue).average().orElse(0);
                out.add(group(g.getValue(), avg, idf));
            }
            out.sort(Comparator.comparingInt((Map<String, Object> m) -> (Integer) m.get("confidence")).reversed()
                    .thenComparing(m -> (String) m.get("id")));
            return out.size() > MAX_GROUPS ? out.subList(0, MAX_GROUPS) : out;
        }

        private Map<String, Object> group(List<Item> members, double avg, Map<String, Double> idf) {
            members.sort(Comparator.comparing(Item::capturedAt).thenComparing(Item::id));
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("id", groupId(members));
            g.put("confidence", (int) Math.round(Math.min(1, avg) * 100));
            // 共同实体：组内至少两条情报都有的，按出现条数、权重排序
            Map<String, Integer> count = new HashMap<>();
            Map<String, Integer> relCount = new HashMap<>();
            for (Item it : members) {
                it.entities().forEach(k -> count.merge(k, 1, Integer::sum));
                it.relations().forEach(k -> relCount.merge(k, 1, Integer::sum));
            }
            List<Map<String, Object>> ents = count.entrySet().stream().filter(e -> e.getValue() >= 2)
                    .sorted(Comparator.comparing((Map.Entry<String, Integer> e) -> -e.getValue())
                            .thenComparing(e -> -idf.get(e.getKey())).thenComparing(Map.Entry::getKey))
                    .limit(8).map(e -> {
                        String[] info = entityInfo.get(e.getKey());
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", e.getKey());
                        m.put("label", info == null ? e.getKey() : info[1]);
                        m.put("type", info == null ? null : info[0]);
                        m.put("count", e.getValue());
                        return m;
                    }).toList();
            List<Map<String, Object>> rels = relCount.entrySet().stream().filter(e -> e.getValue() >= 2)
                    .sorted(Comparator.comparing((Map.Entry<String, Integer> e) -> -e.getValue()).thenComparing(Map.Entry::getKey))
                    .limit(5).map(e -> {
                        String[] r = relationInfo.get(e.getKey());
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("id", e.getKey());
                        m.put("type", r[0]);
                        m.put("source_label", label(r[1]));
                        m.put("target_label", label(r[2]));
                        m.put("count", e.getValue());
                        return m;
                    }).toList();
            Instant first = members.get(0).capturedAt();
            Instant last = members.get(members.size() - 1).capturedAt();
            double span = Duration.between(first, last).toMinutes() / 60.0;
            List<String> dims = new ArrayList<>();
            if (!ents.isEmpty()) {
                dims.add("entity");
            }
            if (!rels.isEmpty()) {
                dims.add("relation");
            }
            if (span <= TIME_WINDOW_HOURS) {
                dims.add("time");
            }
            if (members.stream().map(Item::sourceType).distinct().count() > 1) {
                dims.add("cross_source");
            }
            g.put("dimensions", dims);
            g.put("span_hours", Math.round(span * 10) / 10.0);
            g.put("assets", members.stream().map(it -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", it.id());
                m.put("title", it.title());
                m.put("source_type", it.sourceType());
                m.put("source_id", it.sourceId());
                m.put("captured_at", it.capturedAt().toString());
                m.put("org_id", it.orgId());
                return m;
            }).toList());
            g.put("shared_entities", ents);
            g.put("shared_relations", rels);
            // 跨平台同发现：报道这件事的平台（信源；没有信源的按来源类型），按首次报道时间排序
            List<Map<String, Object>> platforms = platforms(members);
            g.put("platform_count", platforms.size());
            g.put("platforms", platforms);
            return g;
        }

        /** 实体键的名称（实体键已解析过合并，直接取）。 */
        private String labelOf(String key) {
            String[] e = entityInfo.get(key);
            return e == null ? key : e[1];
        }

        private String label(String entityId) {
            String[] e = entityInfo.get(entityId);
            if (e != null && "merged".equals(e[2]) && e[3] != null && entityInfo.containsKey(e[3])) {
                e = entityInfo.get(e[3]);
            }
            return e == null ? entityId : e[1];
        }
    }

    /** 平台键：信源 ID；没有信源（上传的文档、音频）时为来源类型。 */
    static String platform(Item it) {
        return it.sourceId() != null && !it.sourceId().isBlank() ? it.sourceId() : it.sourceType();
    }

    static List<Map<String, Object>> platforms(List<Item> members) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        members.stream().sorted(Comparator.comparing(Item::capturedAt).thenComparing(Item::id)).forEach(it -> {
            Map<String, Object> p = out.computeIfAbsent(platform(it), k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("key", k);
                m.put("source_id", it.sourceId());
                m.put("source_type", it.sourceType());
                m.put("first_at", it.capturedAt().toString());
                m.put("first_asset_id", it.id());
                m.put("count", 0);
                return m;
            });
            p.put("count", (Integer) p.get("count") + 1);
        });
        return new ArrayList<>(out.values());
    }

    static Map<String, Integer> df(List<Item> items) {
        Map<String, Integer> df = new HashMap<>();
        for (Item it : items) {
            it.entities().forEach(k -> df.merge(k, 1, Integer::sum));
        }
        return df;
    }

    static Map<String, Double> idf(Map<String, Integer> df, int n) {
        Map<String, Double> idf = new HashMap<>();
        df.forEach((k, v) -> idf.put(k, Math.log(1 + (double) n / v)));
        return idf;
    }

    static double mass(Item it, Map<String, Double> idf) {
        return it.entities().stream().mapToDouble(idf::get).sum();
    }

    private static Object[] row(java.sql.ResultSet rs, int i) throws java.sql.SQLException {
        return new Object[] {rs.getString(1), rs.getString(2), rs.getString(3), Sql.instant(rs, "captured_at"), rs.getString(5),
                rs.getString(6)};
    }

    private static int find(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    /** 两条情报的得分；不满足连边的证据要求时返回 null。 */
    static Double score(Item a, Item b, double massA, double massB, Map<String, Double> idf, Map<String, Integer> df) {
        Set<String> shared = new HashSet<>(a.entities());
        shared.retainAll(b.entities());
        Set<String> sharedRel = new HashSet<>(a.relations());
        sharedRel.retainAll(b.relations());
        boolean evidence = shared.size() >= 2 || !sharedRel.isEmpty()
                || (shared.size() == 1 && df.get(shared.iterator().next()) <= RARE_DF);
        if (!evidence) {
            return null;
        }
        double sharedMass = shared.stream().mapToDouble(idf::get).sum();
        double denom = Math.min(massA, massB);
        double entity = denom <= 0 ? 0 : Math.min(1, sharedMass / denom);
        double hours = Math.abs(Duration.between(a.capturedAt(), b.capturedAt()).toMinutes()) / 60.0;
        double time = Math.max(0, 1 - hours / TIME_WINDOW_HOURS);
        double cross = a.sourceType() != null && !a.sourceType().equals(b.sourceType()) ? 1 : 0;
        return 0.5 * entity + 0.2 * (sharedRel.isEmpty() ? 0 : 1) + 0.2 * time + 0.1 * cross;
    }

    static String groupId(List<Item> members) {
        try {
            String joined = String.join(",", members.stream().map(Item::id).sorted().toList());
            byte[] d = MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8));
            return "COR-" + HexFormat.of().formatHex(d, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
