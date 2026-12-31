package com.basira.data.graph;

import com.basira.data.domain.DataErrors;
import com.basira.data.event.DataEvents;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.event.EventPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/** 图谱对象的读取、版本记录和依据变化通知（写入和查询共用）。 */
public class GraphRows {

    private com.basira.data.projection.ProjectionQueue projection;

    /** 投影登记（启用 ES / Neo4j 时）。 */
    public void setProjection(com.basira.data.projection.ProjectionQueue projection) {
        this.projection = projection;
    }

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final Clock clock;
    private final String serviceName;

    public GraphRows(JdbcTemplate jdbc, EventPublisher events, Clock clock, String serviceName) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
        this.serviceName = serviceName;
    }

    // ---------------------------------------------------------------- 读取（受行级安全约束：本组织 + PUBLIC）

    public Map<String, Object> entity(String id, boolean lock) {
        List<Map<String, Object>> r = jdbc.query("SELECT * FROM gr_entity WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> entityView(rs), id);
        return r.isEmpty() ? null : r.get(0);
    }

    public Map<String, Object> relation(String id, boolean lock) {
        List<Map<String, Object>> r = jdbc.query("SELECT * FROM gr_relation WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> relationView(rs), id);
        return r.isEmpty() ? null : r.get(0);
    }

    public Map<String, Object> assessment(String id, boolean lock) {
        List<Map<String, Object>> r = jdbc.query("SELECT * FROM gr_assessment WHERE id = ?" + (lock ? " FOR UPDATE" : ""),
                (rs, i) -> assessmentView(rs), id);
        return r.isEmpty() ? null : r.get(0);
    }

    /** 本组织的研判结论（按标题包含或编号查找，最近更新在前）；组织隔离由行级安全策略保证。 */
    public List<Map<String, Object>> assessments(String q, int limit) {
        return assessments(q, null, null, limit);
    }

    /** 同上，可按可能性、置信度（{@code unknown} 表示未填）过滤。取值由调用方校验。 */
    public List<Map<String, Object>> assessments(String q, String likelihood, String confidence, int limit) {
        String s = q == null || q.isBlank() ? null : q.strip();
        boolean unknown = "unknown".equals(confidence);
        String c = unknown ? null : confidence;
        return jdbc.queryForList("""
                SELECT id, title, state, likelihood, confidence, updated_at FROM gr_assessment
                WHERE (?::text IS NULL OR position(lower(?::text) in lower(title)) > 0 OR id = ?)
                  AND (?::text IS NULL OR likelihood = ?) AND (?::text IS NULL OR confidence = ?) AND (NOT ? OR confidence IS NULL)
                ORDER BY updated_at DESC LIMIT ?""", s, s, s, likelihood, likelihood, c, c, unknown, limit);
    }

    public Map<String, Object> object(String type, String id, boolean lock) {
        return switch (type) {
            case "entity" -> entity(id, lock);
            case "relation" -> relation(id, lock);
            case "assessment" -> assessment(id, lock);
            default -> null;
        };
    }

    /**
     * 依据指纹（评审 Z33）：状态、层级、印证强度、关系两端，以及有效证据所在的素材集合。追加或作废证据不改变对象版本，
     * 但会改变素材集合；同一素材重新处理后证据被新结果取代，素材集合不变，不算变化。对象不可见或不存在时返回 null。
     */
    public Map<String, Object> fingerprint(String type, String id) {
        Map<String, Object> o = object(type, id, false);
        if (o == null) {
            return null;
        }
        String col = "relation".equals(type) ? "relation_id" : "entity_id";
        List<String> assets = jdbc.queryForList("SELECT DISTINCT asset_id FROM gr_evidence WHERE " + col
                + " = ? AND voided_at IS NULL ORDER BY 1", String.class, id);
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("version", o.get("version"));
        f.put("state", o.get("state"));
        f.put("tier", o.get("tier"));
        if ("relation".equals(type)) {
            f.put("strength", o.get("corroboration_strength"));
            f.put("ends", o.get("source_entity_id") + ">" + o.get("target_entity_id"));
        } else {
            f.put("merged_into", o.get("merged_into"));
        }
        f.put("assets", assets);
        StringBuilder sb = new StringBuilder();
        for (String k : List.of("state", "tier", "strength", "ends", "merged_into", "assets")) {
            sb.append(k).append('=').append(f.get(k)).append(';');
        }
        f.put("fp", sha256(sb.toString()));
        return f;
    }

    public static String sha256(String s) {
        try {
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(d);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public static Map<String, Object> entityView(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("type", rs.getString("type"));
        m.put("ontology_version", rs.getInt("ontology_version"));
        m.put("label", rs.getString("label"));
        m.put("aliases", Sql.strings(rs, "aliases"));
        m.put("match_keys", Sql.strings(rs, "match_keys"));
        m.put("identifiers", Sql.map(rs, "identifiers"));
        m.put("properties", Sql.map(rs, "properties"));
        m.put("public_entity_id", rs.getString("public_entity_id"));
        m.put("origin", rs.getString("origin"));
        m.put("curated", rs.getBoolean("curated"));
        Double lat = Sql.dbl(rs, "lat");
        m.put("geo", lat == null ? null : geo(lat, rs.getDouble("lng"), rs.getString("geo_source"), Sql.dbl(rs, "geo_precision_km"),
                rs.getString("geo_ref")));
        m.put("tier", rs.getString("tier"));
        m.put("state", rs.getString("state"));
        m.put("machine_confidence", Sql.dbl(rs, "machine_confidence"));
        m.put("analyst_rating", Sql.integer(rs, "analyst_rating"));
        m.put("first_seen", Sql.iso(rs, "first_seen"));
        m.put("last_seen", Sql.iso(rs, "last_seen"));
        m.put("merged_into", rs.getString("merged_into"));
        m.put("promoted_by_approval", rs.getString("promoted_by_approval"));
        m.put("version", rs.getInt("version"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        return m;
    }

    /** 实体坐标：来源（manual / text / gazetteer）、精度（公里）、地名库记录（来源为 gazetteer 时）。 */
    static Map<String, Object> geo(double lat, double lng, String source, Double precisionKm, String ref) {
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("lat", lat);
        g.put("lng", lng);
        g.put("source", source);
        g.put("precision_km", precisionKm);
        g.put("ref", ref);
        return g;
    }

    public static Map<String, Object> relationView(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("source_entity_id", rs.getString("source_entity_id"));
        m.put("target_entity_id", rs.getString("target_entity_id"));
        m.put("type", rs.getString("type"));
        m.put("ontology_version", rs.getInt("ontology_version"));
        m.put("valid_from", Sql.iso(rs, "valid_from"));
        m.put("valid_to", Sql.iso(rs, "valid_to"));
        m.put("description", rs.getString("description"));
        m.put("tier", rs.getString("tier"));
        m.put("state", rs.getString("state"));
        m.put("machine_confidence", Sql.dbl(rs, "machine_confidence"));
        m.put("corroboration_strength", rs.getString("corroboration_strength"));
        m.put("admiralty_reliability", rs.getString("admiralty_reliability"));
        m.put("admiralty_credibility", rs.getString("admiralty_credibility"));
        m.put("first_seen", Sql.iso(rs, "first_seen"));
        m.put("last_seen", Sql.iso(rs, "last_seen"));
        m.put("promoted_by_approval", rs.getString("promoted_by_approval"));
        m.put("adopted_from", rs.getString("adopted_from"));
        m.put("curated", rs.getBoolean("curated"));
        m.put("version", rs.getInt("version"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        return m;
    }

    public static Map<String, Object> assessmentView(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("title", rs.getString("title"));
        m.put("statement", rs.getString("statement"));
        m.put("state", rs.getString("state"));
        m.put("basis", Sql.list(rs, "basis"));
        m.put("analyst_rating", Sql.integer(rs, "analyst_rating"));
        m.put("likelihood", rs.getString("likelihood"));
        m.put("confidence", rs.getString("confidence"));
        m.put("confidence_rationale", rs.getString("confidence_rationale"));
        m.put("alternatives", Sql.list(rs, "alternatives"));
        m.put("gaps", Sql.list(rs, "gaps"));
        m.put("valid_until", Sql.iso(rs, "valid_until"));
        m.put("superseded_by", rs.getString("superseded_by"));
        m.put("approval_id", rs.getString("approval_id"));
        m.put("created_by", rs.getString("created_by"));
        m.put("version", rs.getInt("version"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        return m;
    }

    // ---------------------------------------------------------------- 版本与事件

    private static final Set<String> NOT_DIFFED = Set.of("version", "updated_at", "match_keys");

    /** 记录一个版本：{"字段": [旧值, 新值]}，以及修改后的完整对象。 */
    public void version(String type, Map<String, Object> before, Map<String, Object> after, String reason, String approvalId) {
        BasiraContext ctx = ContextHolder.require();
        Map<String, Object> diff = diff(before, after);
        jdbc.update("""
                INSERT INTO da_object_version (object_type, object_id, version, org_id, changed_by, changed_at, reason,
                  approval_id, diff, snapshot) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                type, after.get("id"), after.get("version"), after.get("org_id"), ctx.actorId(), Sql.ts(clock.instant()),
                reason, approvalId, Sql.jsonb(diff), Sql.jsonb(after));
    }

    public static Map<String, Object> diff(Map<String, Object> before, Map<String, Object> after) {
        Map<String, Object> diff = new LinkedHashMap<>();
        for (var e : after.entrySet()) {
            if (NOT_DIFFED.contains(e.getKey())) {
                continue;
            }
            Object old = before == null ? null : before.get(e.getKey());
            if (!Objects.equals(old, e.getValue())) {
                diff.put(e.getKey(), java.util.Arrays.asList(old, e.getValue()));
            }
        }
        return diff;
    }

    /** 在当前上下文（结论所属组织）中发出一条 {@code data.events} 事件。 */
    public void publish(String key, String type, Map<String, Object> data) {
        events.publish(DataEvents.TOPIC, key, type, data);
    }

    public void graphChanged(List<Map<String, Object>> changed, List<String> evidence, String reason) {
        if (changed.isEmpty() && evidence.isEmpty()) {
            return;
        }
        if (projection != null) {
            for (Map<String, Object> c : changed) {
                projection.graphObject(String.valueOf(c.get("object_type")), String.valueOf(c.get("object_id")));
            }
        }
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("objects", changed);
        data.put("evidence_ids", evidence);
        data.put("reason", reason);
        String key = changed.isEmpty() ? evidence.get(0) : String.valueOf(changed.get(0).get("object_id"));
        events.publish(DataEvents.TOPIC, key, "data.graph.changed", data);
    }

    /**
     * 对象变化后，通知以它为依据的研判结论（可能在其他组织：公共对象被各组织引用）。
     * 事件按结论所属组织发出；不读取其他组织的数据，只用数据库函数返回的 ID、标题和作者。
     */
    public void basisChanged(Collection<Map<String, Object>> changed, Set<String> excludeAssessments) {
        BasiraContext ctx = ContextHolder.require();
        Map<String, String[]> seen = new LinkedHashMap<>();
        Map<String, List<Map<String, Object>>> causes = new LinkedHashMap<>();
        for (Map<String, Object> c : changed) {
            String type = (String) c.get("object_type");
            String id = (String) c.get("object_id");
            jdbc.query("SELECT id, org_id, title, created_by FROM da_assessments_based_on(?, ?)", rs -> {
                String aid = rs.getString(1);
                if (excludeAssessments.contains(aid) || aid.equals(id)) {
                    return;
                }
                seen.putIfAbsent(aid, new String[] {rs.getString(2), rs.getString(3), rs.getString(4)});
                causes.computeIfAbsent(aid, k -> new java.util.ArrayList<>()).add(Map.of("object_type", type, "object_id", id,
                        "version", c.get("version")));
            }, type, id);
        }
        seen.forEach((aid, a) -> {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("assessment_id", aid);
            data.put("title", a[1]);
            data.put("author_id", a[2]);
            data.put("changed_objects", causes.get(aid));
            BasiraContext target = BasiraContext.service(serviceName, a[0], ctx.permissions(), ctx.traceId());
            ContextHolder.runWith(target, () -> events.publish(DataEvents.TOPIC, aid, "data.assessment.basis-changed", data));
        });
    }

    public static Map<String, Object> ref(String type, Map<String, Object> obj) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("object_type", type);
        m.put("object_id", obj.get("id"));
        m.put("version", obj.get("version"));
        return m;
    }

    public static BasiraException notFound() {
        return new BasiraException(DataErrors.OBJECT_NOT_FOUND);
    }
}
