package com.basira.biz.corroboration;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.client.DataClient;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.outbound.Outbound;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 交叉印证（第 3 章）：对候选关系按五个统一维度评分，给出强度、理由和缺失项。只给建议，不改变可信状态（B2）。
 * 印证记录以“组织 + 对象类型 + 对象 ID”为唯一键，重算时更新同一条记录，旧版本存入历史表。
 * 规则集按组织、按版本管理，发布需要审批；组织没有发布过规则集时使用内置默认值（版本 0）。
 */
public class Corroborator implements ApprovalHandler {

    public static final String EDIT = "biz.corroboration-ruleset:edit";
    public static final String BIZ_TYPE = "corroboration_ruleset_publish";
    public static final List<String> DIMENSIONS = List.of("independence", "time", "space", "identity", "behavior");
    public static final Map<String, Object> DEFAULT = Map.of(
            "time_window_hours", 6, "space_threshold_km", 30,
            "vector_tolerance_deg", 45, "track_min_anchors", 2, "track_max_candidates", 20,
            "weights", Map.of("independence", 0.35, "time", 0.15, "space", 0.2, "identity", 0.15, "behavior", 0.15),
            "behavior_map", List.of(
                    // 手法 → 航迹特征的默认对应（doc/航迹参与交叉印证设计.md 10.2）；match：all 全部满足，any 任一满足
                    Map.of("method_tag", "transponder_off", "track_features", List.of("transponder_gap"), "match", "all"),
                    Map.of("method_tag", "ais_dark", "track_features", List.of("ais_dark"), "match", "all"),
                    Map.of("method_tag", "identity_spoof", "track_features", List.of("identity_mismatch", "callsign_change"), "match", "any"),
                    Map.of("method_tag", "pose_as_civil", "track_features", List.of("identity_mismatch"), "match", "all"),
                    Map.of("method_tag", "hidden_identity", "track_features", List.of("placeholder_address"), "match", "all"),
                    Map.of("method_tag", "low_level_entry", "track_features", List.of("low_altitude"), "match", "all"),
                    Map.of("method_tag", "loiter", "track_features", List.of("loiter"), "match", "all"),
                    Map.of("method_tag", "emergency_descent", "track_features", List.of("rapid_descent"), "match", "all"),
                    Map.of("method_tag", "distress_signal", "track_features", List.of("emergency_squawk"), "match", "all")));

    public record Ruleset(int version, double windowHours, Map<String, Double> weights, TrackCorroboration.Params track) {
        public Ruleset(int version, double windowHours, Map<String, Double> weights) {
            this(version, windowHours, weights, params(DEFAULT));
        }
    }

    /** 规则集里航迹参与印证的参数（doc/航迹参与交叉印证设计.md 4.3），旧规则集没有的按默认值。 */
    @SuppressWarnings("unchecked")
    static TrackCorroboration.Params params(Map<String, Object> cfg) {
        List<TrackCorroboration.BehaviorRule> map = new ArrayList<>();
        for (Map<String, Object> b : (List<Map<String, Object>>) cfg.getOrDefault("behavior_map", List.of())) {
            map.add(new TrackCorroboration.BehaviorRule(String.valueOf(b.get("method_tag")),
                    (List<String>) b.getOrDefault("track_features", List.of()), "any".equals(b.get("match"))));
        }
        return new TrackCorroboration.Params(num(cfg, "time_window_hours", 6), num(cfg, "space_threshold_km", 30),
                num(cfg, "vector_tolerance_deg", 45), (int) num(cfg, "track_min_anchors", 2), (int) num(cfg, "track_max_candidates", 20),
                map);
    }

    private static double num(Map<String, Object> cfg, String k, double dflt) {
        return cfg.get(k) instanceof Number n ? n.doubleValue() : dflt;
    }

    public record Result(String objectId, String strength, double score, Map<String, Object> dimensions, List<String> missing,
                         String suggestedCredibility, List<String> evidenceIds, boolean changed, int recordVersion) {
    }

    private final JdbcTemplate jdbc;
    private final DataClient data;
    private final ObjectProvider<ApprovalEngine> approvals;
    private final Outbound outbound;
    private final ObjectMapper json;
    private final Clock clock;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    private TrackCorroboration tracks;
    private com.basira.biz.ontology.OntologyService ontology;

    /** 航迹参与印证（没有设置时 space、behavior 照旧记为缺失）。 */
    public void setTracks(TrackCorroboration tracks) {
        this.tracks = tracks;
    }

    /** 规则集草稿校验手法编码用。 */
    public void setOntology(com.basira.biz.ontology.OntologyService ontology) {
        this.ontology = ontology;
    }

    public Corroborator(JdbcTemplate jdbc, org.springframework.transaction.support.TransactionTemplate tx, DataClient data,
                        ObjectProvider<ApprovalEngine> approvals, Outbound outbound, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.data = data;
        this.approvals = approvals;
        this.outbound = outbound;
        this.json = json;
        this.clock = clock;
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    // ---------------------------------------------------------------- 评分

    /** 印证一条关系：读取证据（数据服务），计算并保存印证记录。调用方须在组织上下文中执行，本方法自行开启事务写入。 */
    @SuppressWarnings("unchecked")
    public Result relation(String relationId) {
        Map<String, Object> lineage = data.lineage("relation", relationId);
        Map<String, Object> rel = (Map<String, Object>) lineage.get("object");
        List<Map<String, Object>> evidence = (List<Map<String, Object>>) lineage.getOrDefault("evidence", List.of());
        Ruleset rs = current();
        Map<String, Object> dims = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        List<Instant> evidenceAt = evidence.stream().map(e -> e.get("captured_at")).filter(x -> x != null)
                .map(x -> Instant.parse(x.toString())).toList();

        // 航迹（doc/航迹参与交叉印证设计.md 第 4 章）：两端实体对应的航迹、关系地点附近有特征的航迹；锚点够的算一个信源族
        TrackCorroboration.Outcome track = new TrackCorroboration.Outcome(List.of(), null, null, List.of(), List.of());
        if (tracks != null) {
            List<Map<String, Object>> ends = new ArrayList<>();
            if (lineage.get("endpoints") instanceof List<?> l) {
                l.forEach(x -> ends.add(x instanceof Map<?, ?> m ? (Map<String, Object>) m : null));
            }
            Set<String> methods = new LinkedHashSet<>();
            evidence.forEach(e -> {
                if (e.get("method_tags") instanceof List<?> t) {
                    t.forEach(x -> methods.add(String.valueOf(x)));
                }
            });
            try {
                track = tracks.evaluate(TrackCorroboration.endpoints(ends), TrackCorroboration.locations(ends), methods, evidenceAt, rs.track());
            } catch (RuntimeException e) {
                // 航迹只加分：查不到航迹时照旧印证
                org.slf4j.LoggerFactory.getLogger(Corroborator.class).warn("Track corroboration of {} skipped: {}", relationId, e.toString());
            }
        }
        List<TrackCorroboration.Match> counted = track.counted();

        // 信源独立性：按信源族计数，同一信源族只算一次；素材数扣除同源转载
        Set<String> families = new LinkedHashSet<>();
        Set<String> assets = new LinkedHashSet<>();
        for (Map<String, Object> e : evidence) {
            if (e.get("source_family") != null) {
                families.add((String) e.get("source_family"));
            }
            if (e.get("asset_id") != null) {
                assets.add((String) e.get("asset_id"));
            }
        }
        if (!counted.isEmpty()) {
            families.add(TrackCorroboration.FAMILY);
        }
        Syndication syn = syndication(evidence);
        double independence = families.size() >= 3 ? 1 : families.size() == 2 ? 0.7 : 0;
        String assetNote = syn.merged().isEmpty() ? assets.size() + " 份素材"
                : assets.size() + " 份素材，其中独立 " + syn.independent() + " 份（同源转载按一份计：" + String.join("；", syn.merged()) + "）";
        dims.put("independence", dim(independence, families.size() + " 个信源族 " + families + "，" + assetNote
                + (counted.isEmpty() ? "" : "，相关航迹 " + counted.size() + " 条")));

        // 时间一致性：采集时间跨度在窗口内得 1，超出后线性递减（跨度达到两倍窗口时为 0）
        List<Instant> times = java.util.stream.Stream.concat(evidenceAt.stream(), track.times().stream()).sorted().toList();
        if (times.isEmpty()) {
            missing.add("time");
        } else {
            double span = Duration.between(times.get(0), times.get(times.size() - 1)).toMinutes() / 60.0;
            double t = span <= rs.windowHours() ? 1 : Math.max(0, 1 - (span - rs.windowHours()) / rs.windowHours());
            dims.put("time", dim(round(t), String.format("跨度 %.1f 小时，窗口 %.0f 小时", span, rs.windowHours())));
        }

        // 空间一致性、行为一致性：只有计入的航迹能算（4.3）；没有时记为缺失
        if (track.space() != null) {
            dims.put("space", track.space());
        } else {
            missing.add("space");
        }
        if (track.behavior() != null) {
            dims.put("behavior", track.behavior());
        } else {
            missing.add("behavior");
        }

        // 身份一致性：两端实体的消歧依据中较弱的一个。每一端取这条关系的证据所在素材中最好的依据（评审 Z10），
        // 而不是实体历史上最强的依据；没有按素材的记录时（旧数据）才用实体级的记录
        List<String> bases = new ArrayList<>();
        Object assetIds = Sql.array(new ArrayList<>(assets));
        for (String k : List.of("source_entity_id", "target_entity_id")) {
            List<String> b = jdbc.queryForList("""
                    SELECT basis FROM biz_identity_asset WHERE entity_id = ? AND asset_id = ANY (?)
                    ORDER BY CASE basis WHEN 'identifier' THEN 0 WHEN 'name' THEN 1 ELSE 2 END LIMIT 1""",
                    String.class, rel.get(k), assetIds);
            if (b.isEmpty()) {
                b = jdbc.queryForList("SELECT basis FROM biz_identity WHERE entity_id = ?", String.class, rel.get(k));
            }
            bases.addAll(b);
        }
        if (bases.isEmpty()) {
            missing.add("identity");
        } else {
            double id = bases.stream().mapToDouble(b -> switch (b) {
                case "identifier" -> 1.0;
                case "name" -> 0.5;
                default -> 0.0;
            }).min().orElse(0);
            dims.put("identity", dim(id, "消歧依据：" + bases));
        }

        double wsum = 0;
        double total = 0;
        for (Map.Entry<String, Object> d : dims.entrySet()) {
            double w = rs.weights().getOrDefault(d.getKey(), 0.0);
            wsum += w;
            total += w * (Double) ((Map<String, Object>) d.getValue()).get("score");
        }
        double score = wsum == 0 ? 0 : round(total / wsum);
        String strength = score >= 0.75 && independence >= 0.7 ? "strong" : score >= 0.5 ? "mid" : "weak";
        if (families.size() <= 1 && "strong".equals(strength)) {
            strength = "mid";
        }
        // 航迹参与时要到 strong：三类信源齐全，或空间、行为两个维度都满分（第 10 章第 3 项）
        if (!counted.isEmpty() && "strong".equals(strength) && families.size() < 3
                && !(scoreOf(dims, "space") >= 1 && scoreOf(dims, "behavior") >= 1)) {
            strength = "mid";
        }
        String credibility = switch (strength) {
            case "strong" -> "2";
            case "mid" -> "3";
            default -> "4";
        };
        List<String> evidenceIds = evidence.stream().map(e -> (String) e.get("id")).filter(x -> x != null).toList();
        StringBuilder narrative = new StringBuilder("强度 " + strength + "（加权得分 " + score + "）；" + dims.entrySet().stream()
                .map(e -> e.getKey() + "=" + ((Map<String, Object>) e.getValue()).get("score")).toList()
                + (missing.isEmpty() ? "" : "；缺失 " + missing));
        for (TrackCorroboration.Match m : track.tracks()) {
            narrative.append("\n").append(m.note());
        }
        String fs = strength;
        TrackCorroboration.Outcome tk = track;
        return tx.execute(st -> save(relationId, rs.version(), fs, score, dims, missing, credibility, evidenceIds, narrative.toString(), tk));
    }

    @SuppressWarnings("unchecked")
    private static double scoreOf(Map<String, Object> dims, String k) {
        return dims.get(k) instanceof Map<?, ?> m && m.get("score") instanceof Number n ? n.doubleValue() : -1;
    }

    static final String SEGMENT_TASK = "corroboration-segment";

    /** 异步任务：保留印证引用的航迹段（数据服务 da_track_segment，ref_type = corroboration）。 */
    public static com.basira.biz.outbound.Outbound.Task segmentTask(DataClient data) {
        return new com.basira.biz.outbound.Outbound.Task() {
            @Override
            public String kind() {
                return SEGMENT_TASK;
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                data.retainTrack(String.valueOf(p.get("track_key")), Map.of("from", p.get("from"), "to", p.get("to"),
                        "ref_type", "corroboration", "ref_id", p.get("corroboration_id"), "reason", "cross corroboration"), "biz:" + jobId);
            }
        };
    }

    /** 本次引用的航迹集合（判断记录是否变化）：航迹键、是否计入、锚点。 */
    private static Set<String> trackSignature(List<TrackCorroboration.Match> l) {
        Set<String> s = new java.util.TreeSet<>();
        l.forEach(m -> s.add(m.trackKey() + "|" + m.counted() + "|" + m.anchors()));
        return s;
    }

    /** 关注点按关系重写（航迹侧触发用）。 */
    private void rewriteWatches(String org, String relationId, List<TrackCorroboration.Watch> watches) {
        jdbc.update("DELETE FROM biz_corroboration_watch WHERE relation_id = ?", relationId);
        for (TrackCorroboration.Watch w : watches) {
            jdbc.update("""
                    INSERT INTO biz_corroboration_watch (org_id, relation_id, kind, track_key, lat, lng, radius_km, from_ts, to_ts)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", org, relationId, w.kind(), w.trackKey(), w.lat(), w.lng(), w.radiusKm(),
                    Sql.ts(w.from()), Sql.ts(w.to()));
        }
    }

    private void saveTracks(String org, String corId, int version, List<TrackCorroboration.Match> l) {
        for (TrackCorroboration.Match m : l) {
            jdbc.update("""
                    INSERT INTO biz_corroboration_track (corroboration_id, org_id, record_version, track_key, track_kind, callsign, counted,
                      anchors, link_strength, entity_id, location_id, closest_km, closest_at, bearing_delta_deg, approaching, features, methods,
                      segment_from, segment_to, note) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    corId, org, version, m.trackKey(), m.kind(), m.callsign() == null ? null : m.callsign().strip(), m.counted(),
                    Sql.array(m.anchors()), m.linkStrength(), m.entityId(), m.locationId(), m.closestKm(),
                    m.closestAt() == null ? null : Sql.ts(m.closestAt()), m.bearingDelta(), m.approaching(), Sql.array(m.features()),
                    Sql.array(m.methods()), Sql.ts(m.segmentFrom()), Sql.ts(m.segmentTo()), m.note());
            if (m.counted()) {
                outbound.enqueue(SEGMENT_TASK, m.trackKey(), Map.of("track_key", m.trackKey(), "from", m.segmentFrom().toString(),
                        "to", m.segmentTo().toString(), "corroboration_id", corId));
            }
        }
    }

    /** 某个印证记录版本引用的航迹。 */
    public List<Map<String, Object>> tracks(String corroborationId, int version) {
        return jdbc.query("SELECT * FROM biz_corroboration_track WHERE corroboration_id = ? AND record_version = ? ORDER BY counted DESC, closest_km",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("track_key", rs.getString("track_key"));
                    m.put("track_kind", rs.getString("track_kind"));
                    m.put("callsign", rs.getString("callsign"));
                    m.put("counted", rs.getBoolean("counted"));
                    m.put("anchors", Sql.strings(rs, "anchors"));
                    m.put("link_strength", rs.getString("link_strength"));
                    m.put("entity_id", rs.getString("entity_id"));
                    m.put("location_id", rs.getString("location_id"));
                    m.put("closest_km", Sql.dbl(rs, "closest_km"));
                    m.put("closest_at", Sql.iso(rs, "closest_at"));
                    m.put("bearing_delta_deg", Sql.dbl(rs, "bearing_delta_deg"));
                    m.put("approaching", rs.getObject("approaching"));
                    m.put("features", Sql.strings(rs, "features"));
                    m.put("methods", Sql.strings(rs, "methods"));
                    m.put("segment_from", Sql.iso(rs, "segment_from"));
                    m.put("segment_to", Sql.iso(rs, "segment_to"));
                    m.put("note", rs.getString("note"));
                    return m;
                }, corroborationId, version);
    }

    private Result save(String objectId, int rsVersion, String strength, double score, Map<String, Object> dims,
                        List<String> missing, String credibility, List<String> evidenceIds, String narrative,
                        TrackCorroboration.Outcome track) {
        Instant now = clock.instant();
        String org = ContextHolder.require().orgId();
        List<Map<String, Object>> prev = jdbc.queryForList("""
                SELECT id, version, strength, weighted_score, evidence_ids, ruleset_version FROM biz_corroboration
                WHERE object_type = 'relation' AND object_id = ? FOR UPDATE""", objectId);
        rewriteWatches(org, objectId, track.watches());
        if (prev.isEmpty()) {
            String id = Ids.next("COR");
            jdbc.update("""
                    INSERT INTO biz_corroboration (id, org_id, object_type, object_id, ruleset_version, strength, weighted_score, dimensions,
                      missing_dimensions, suggested_credibility, evidence_ids, narrative, updated_at)
                    VALUES (?, ?, 'relation', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, org, objectId, rsVersion, strength,
                    score, Sql.jsonb(dims), Sql.array(missing), credibility, Sql.array(evidenceIds), narrative, Sql.ts(now));
            saveTracks(org, id, 1, track.tracks());
            return new Result(objectId, strength, score, dims, missing, credibility, evidenceIds, true, 1);
        }
        Map<String, Object> p = prev.get(0);
        int version = ((Number) p.get("version")).intValue();
        Set<String> before = new java.util.TreeSet<>(jdbc.query("""
                SELECT track_key, counted, anchors FROM biz_corroboration_track WHERE corroboration_id = ? AND record_version = ?""",
                (rs, i) -> rs.getString(1) + "|" + rs.getBoolean(2) + "|" + Sql.strings(rs, "anchors"), p.get("id"), version));
        boolean changed = !strength.equals(p.get("strength"))
                || Math.abs(((Number) p.get("weighted_score")).doubleValue() - score) > 1e-6
                || ((Number) p.get("ruleset_version")).intValue() != rsVersion
                || !List.of(arr(p.get("evidence_ids"))).equals(evidenceIds)
                || !before.equals(trackSignature(track.tracks()));
        if (!changed) {
            return new Result(objectId, strength, score, dims, missing, credibility, evidenceIds, false, version);
        }
        jdbc.update("INSERT INTO biz_corroboration_history SELECT * FROM biz_corroboration WHERE id = ?", p.get("id"));
        jdbc.update("""
                UPDATE biz_corroboration SET ruleset_version = ?, strength = ?, weighted_score = ?, dimensions = ?, missing_dimensions = ?,
                  suggested_credibility = ?, evidence_ids = ?, narrative = ?, version = version + 1, updated_at = ? WHERE id = ?""",
                rsVersion, strength, score, Sql.jsonb(dims), Sql.array(missing), credibility, Sql.array(evidenceIds), narrative,
                Sql.ts(now), p.get("id"));
        saveTracks(org, (String) p.get("id"), version + 1, track.tracks());
        return new Result(objectId, strength, score, dims, missing, credibility, evidenceIds, true, version + 1);
    }

    private static String[] arr(Object a) {
        if (a == null) {
            return new String[0];
        }
        try {
            return (String[]) ((java.sql.Array) a).getArray();
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 同源转载识别的结果：独立素材数，以及被合并的素材（“被合并 → 保留”）。 */
    public record Syndication(int independent, List<String> merged) {
    }

    /**
     * 同源转载：同一信源族内，标题或证据原文（归一化后）相同的不同素材是同一篇内容被抓取或转发了多次，按一份独立采集计。
     * 只在信源族内比较；过短的标题、原文不参与（太容易巧合相同）。
     */
    @SuppressWarnings("unchecked")
    public static Syndication syndication(List<Map<String, Object>> evidence) {
        Map<String, Set<String>> prints = new LinkedHashMap<>(); // 素材 → 指纹
        for (Map<String, Object> e : evidence) {
            Object asset = e.get("asset_id");
            if (asset == null) {
                continue;
            }
            String family = String.valueOf(e.get("source_family"));
            Set<String> p = prints.computeIfAbsent(asset.toString(), k -> new LinkedHashSet<>());
            if (e.get("asset") instanceof Map<?, ?> a) {
                String title = fingerprint(((Map<String, Object>) a).get("title"));
                if (title.length() >= MIN_TITLE_PRINT) {
                    p.add(family + "|t|" + title);
                }
            }
            String snippet = fingerprint(e.get("snippet"));
            if (snippet.length() >= MIN_SNIPPET_PRINT) {
                p.add(family + "|s|" + snippet);
            }
        }
        List<String> ids = new ArrayList<>(prints.keySet());
        int[] parent = new int[ids.size()];
        for (int i = 0; i < parent.length; i++) {
            parent[i] = i;
        }
        Map<String, Integer> firstByPrint = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            for (String p : prints.get(ids.get(i))) {
                Integer j = firstByPrint.putIfAbsent(p, i);
                if (j != null) {
                    parent[root(parent, i)] = root(parent, j);
                }
            }
        }
        Map<Integer, List<String>> groups = new LinkedHashMap<>();
        for (int i = 0; i < ids.size(); i++) {
            groups.computeIfAbsent(root(parent, i), k -> new ArrayList<>()).add(ids.get(i));
        }
        List<String> merged = new ArrayList<>();
        for (List<String> g : groups.values()) {
            if (g.size() > 1) {
                merged.add(String.join("、", g.subList(1, g.size())) + " → " + g.get(0));
            }
        }
        return new Syndication(groups.size(), merged);
    }

    static final int MIN_TITLE_PRINT = 12;
    static final int MIN_SNIPPET_PRINT = 20;

    private static int root(int[] parent, int i) {
        while (parent[i] != i) {
            parent[i] = parent[parent[i]];
            i = parent[i];
        }
        return i;
    }

    /** 归一化指纹：小写，标点、符号、空白合并为一个空格，最多 160 字。 */
    static String fingerprint(Object text) {
        if (text == null) {
            return "";
        }
        String s = text.toString().toLowerCase(java.util.Locale.ROOT).replaceAll("(?U)[\\s\\p{P}\\p{S}]+", " ").trim();
        return s.length() > 160 ? s.substring(0, 160) : s;
    }

    private static Map<String, Object> dim(double score, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("score", round(score));
        m.put("note", note);
        return m;
    }

    private static double round(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    public Optional<Map<String, Object>> record(String objectType, String objectId) {
        return jdbc.query("SELECT * FROM biz_corroboration WHERE object_type = ? AND object_id = ?", (rs, i) -> row(rs),
                objectType, objectId).stream().findFirst();
    }

    public List<Map<String, Object>> history(String objectType, String objectId) {
        return jdbc.query("SELECT * FROM biz_corroboration_history WHERE object_type = ? AND object_id = ? ORDER BY version DESC",
                (rs, i) -> row(rs), objectType, objectId);
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("object_type", rs.getString("object_type"));
        m.put("object_id", rs.getString("object_id"));
        m.put("ruleset_version", rs.getInt("ruleset_version"));
        m.put("strength", rs.getString("strength"));
        m.put("weighted_score", rs.getDouble("weighted_score"));
        m.put("dimensions", Sql.map(rs, "dimensions"));
        m.put("missing_dimensions", Sql.strings(rs, "missing_dimensions"));
        m.put("suggested_credibility", rs.getString("suggested_credibility"));
        m.put("evidence_ids", Sql.strings(rs, "evidence_ids"));
        m.put("narrative", rs.getString("narrative"));
        m.put("version", rs.getInt("version"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        return m;
    }

    // ---------------------------------------------------------------- 规则集

    @SuppressWarnings("unchecked")
    public Ruleset current() {
        Map<String, Object> cfg = DEFAULT;
        int version = 0;
        List<Map<String, Object>> l = jdbc.queryForList(
                "SELECT version, config::text AS c FROM biz_corroboration_ruleset WHERE status = 'PUBLISHED' ORDER BY version DESC LIMIT 1");
        if (!l.isEmpty()) {
            version = ((Number) l.get(0).get("version")).intValue();
            cfg = parse((String) l.get(0).get("c"));
        }
        Map<String, Double> w = new LinkedHashMap<>();
        ((Map<String, Object>) cfg.get("weights")).forEach((k, v) -> w.put(k, ((Number) v).doubleValue()));
        return new Ruleset(version, ((Number) cfg.get("time_window_hours")).doubleValue(), w, params(cfg));
    }

    public Map<String, Object> rulesets() {
        Map<String, Object> out = new LinkedHashMap<>();
        Ruleset c = current();
        out.put("current_version", c.version());
        out.put("default", DEFAULT);
        out.put("versions", jdbc.query("SELECT * FROM biz_corroboration_ruleset ORDER BY version DESC", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", rs.getInt("version"));
            m.put("status", rs.getString("status"));
            m.put("config", Sql.map(rs, "config"));
            m.put("row_version", rs.getInt("row_version"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            return m;
        }));
        return out;
    }

    /** 保存草稿（没有草稿时新建版本）。 */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> saveDraft(Map<String, Object> body) {
        Map<String, Object> cfg = validate(Json.map(body, "config", true));
        // 手法编码要在本体里（4.3）
        if (ontology != null) {
            Set<String> codes = ontology.current().methodTags();
            for (Map<String, Object> b : (List<Map<String, Object>>) cfg.get("behavior_map")) {
                if (!codes.contains(String.valueOf(b.get("method_tag")))) {
                    throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.field", "behavior_map." + b.get("method_tag")));
                }
            }
        }
        List<Map<String, Object>> drafts = jdbc.queryForList(
                "SELECT version, status, row_version FROM biz_corroboration_ruleset WHERE status IN ('DRAFT', 'PENDING_APPROVAL')");
        if (!drafts.isEmpty()) {
            if ("PENDING_APPROVAL".equals(drafts.get(0).get("status"))) {
                throw new BasiraException(BizErrors.LOCKED);
            }
            int n = jdbc.update("""
                    UPDATE biz_corroboration_ruleset SET config = ?, updated_at = ?, row_version = row_version + 1
                    WHERE version = ? AND row_version = ?""", Sql.jsonb(cfg), Sql.ts(clock.instant()), drafts.get(0).get("version"),
                    Json.integer(body, "row_version", 1, Integer.MAX_VALUE, true));
            if (n == 0) {
                throw new BasiraException(BizErrors.VERSION_CONFLICT);
            }
        } else {
            Integer next = jdbc.queryForObject("SELECT coalesce(max(version), 0) + 1 FROM biz_corroboration_ruleset", Integer.class);
            jdbc.update("""
                    INSERT INTO biz_corroboration_ruleset (id, org_id, version, config, status, created_by, updated_at)
                    VALUES (?, ?, ?, ?, 'DRAFT', ?, ?)""", Ids.next("CRS"), ContextHolder.require().orgId(), next, Sql.jsonb(cfg),
                    ContextHolder.require().actorId(), Sql.ts(clock.instant()));
        }
        return rulesets();
    }

    @Transactional
    public Map<String, Object> submit() {
        List<Integer> drafts = jdbc.queryForList("SELECT version FROM biz_corroboration_ruleset WHERE status = 'DRAFT'", Integer.class);
        if (drafts.isEmpty()) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.rule.no_draft"));
        }
        int v = drafts.get(0);
        jdbc.update("UPDATE biz_corroboration_ruleset SET status = 'PENDING_APPROVAL', row_version = row_version + 1 WHERE version = ?", v);
        Optional<String> a = approvals.getObject().submit(new ApprovalEngine.Submission(BIZ_TYPE, "ruleset-v" + v, v,
                "印证规则集第 " + v + " 版", Map.of("version", v)));
        if (a.isEmpty()) {
            publish(v);
        }
        return rulesets();
    }

    @Override
    public void onApproved(Context c) {
        publish(((Number) c.payload().get("version")).intValue());
    }

    /** 发布：旧版本停用；最近 30 天内更新过、使用旧版本的印证记录登记重算（候选对象，3.3）。 */
    private void publish(int v) {
        jdbc.update("UPDATE biz_corroboration_ruleset SET status = 'RETIRED' WHERE status = 'PUBLISHED'");
        jdbc.update("UPDATE biz_corroboration_ruleset SET status = 'PUBLISHED', updated_at = ?, row_version = row_version + 1 WHERE version = ?",
                Sql.ts(clock.instant()), v);
        List<String> stale = jdbc.queryForList("""
                SELECT object_id FROM biz_corroboration WHERE object_type = 'relation' AND ruleset_version < ? AND updated_at > ?
                ORDER BY updated_at DESC LIMIT 1000""", String.class, v, Sql.ts(clock.instant().minus(Duration.ofDays(30))));
        if (!stale.isEmpty()) {
            outbound.enqueue("recorroborate", "ruleset-v" + v, Map.of("relation_ids", stale));
        }
    }

    @Override
    public void onRejected(Context c) {
        jdbc.update("UPDATE biz_corroboration_ruleset SET status = 'DRAFT', row_version = row_version + 1 WHERE version = ? AND status = 'PENDING_APPROVAL'",
                ((Number) c.payload().get("version")).intValue());
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> validate(Map<String, Object> cfg) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("time_window_hours", Json.integer(cfg, "time_window_hours", 1, 24 * 30, true));
        out.put("space_threshold_km", Json.integer(cfg, "space_threshold_km", 1, 5000, true));
        // 航迹参与印证的参数（4.3），可省略
        Integer vt = Json.integer(cfg, "vector_tolerance_deg", 1, 180, false);
        out.put("vector_tolerance_deg", vt == null ? 45 : vt);
        Integer ma = Json.integer(cfg, "track_min_anchors", 2, 3, false);
        out.put("track_min_anchors", ma == null ? 2 : ma);
        Integer mc = Json.integer(cfg, "track_max_candidates", 1, 50, false);
        out.put("track_max_candidates", mc == null ? 20 : mc);
        Map<String, Object> w = Json.map(cfg, "weights", true);
        Map<String, Object> weights = new LinkedHashMap<>();
        double sum = 0;
        for (String d : DIMENSIONS) {
            Double x = Json.number(w.get(d), "weights");
            if (x == null || x < 0 || x > 1) {
                throw Json.bad("weights");
            }
            weights.put(d, x);
            sum += x;
        }
        if (Math.abs(sum - 1) > 0.001 || w.size() != DIMENSIONS.size()) {
            throw Json.bad("weights");
        }
        out.put("weights", weights);
        List<Map<String, Object>> bm = new java.util.ArrayList<>();
        java.util.Set<String> seenTags = new java.util.HashSet<>();
        for (Map<String, Object> b : Json.maps(cfg.get("behavior_map"), "behavior_map")) {
            String tag = Json.text(b, "method_tag", 48, true);
            List<String> features = Json.strings(b.get("track_features"), "behavior_map", 20, 48);
            Object match = b.getOrDefault("match", "all");
            if (!seenTags.add(tag) || features.isEmpty() || !("all".equals(match) || "any".equals(match)) || bm.size() >= 100) {
                throw Json.bad("behavior_map");
            }
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("method_tag", tag);
            e.put("track_features", features);
            e.put("match", match);
            bm.add(e);
        }
        out.put("behavior_map", bm);
        return out;
    }

    private Map<String, Object> parse(String s) {
        try {
            return json.readValue(s, new TypeReference<>() { });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
