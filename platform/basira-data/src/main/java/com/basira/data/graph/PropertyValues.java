package com.basira.data.graph;

import com.basira.data.support.Sql;
import com.basira.sdk.core.id.Ids;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 属性按来源保存（评审 R5-P04、阶段 2 第 2-8e 项）。每个属性值是一条断言：来源类别、素材、提及、可靠度、录入人、时间。
 * 实体上的 {@code properties} 只是显示值的投影，由 {@link #project(String)} 计算：
 * 人工录入（含启用前已有的值）优先于模型抽取；同类按来源可靠度（A 最高，未评级最后）、信息可信度，再按时间新近。
 * 同一属性有不同取值时为冲突，实体详情显示冲突和各来源的值。
 * <p>本类只做读写，不检查权限和本体；调用方（{@link GraphService}、机器处理结果写入）负责。所有调用在调用方的事务中。
 */
public class PropertyValues {

    public static final Set<String> KINDS = Set.of("manual", "extracted", "legacy");
    private static final String RANK = "(source_kind = 'extracted'), reliability NULLS LAST, credibility NULLS LAST, asserted_at DESC, id";

    /** 一个值的来源。 */
    public record Source(String kind, String assetId, String assetOrgId, String segmentId, String mentionId, String reliability,
                         Integer credibility, String note, String assertedBy) {
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private final JdbcTemplate jdbc;
    private final Clock clock;

    /** 属性值转为 jsonb 参数。{@link Sql#jsonb} 把字符串当作已序列化的 JSON，这里统一先序列化（文本值也成为 JSON 字符串）。 */
    private static Object json(Object value) {
        try {
            return Sql.jsonb(JSON.writeValueAsString(value));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    public PropertyValues(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * 新增一个来源的值。同一来源（类别 + 素材）对同一属性已有相同的有效值时不重复写入，返回已有的值。
     * @return 值的 id
     */
    public String add(String orgId, String entityId, String property, Object value, Source src) {
        List<String> same = jdbc.queryForList("""
                SELECT id FROM gr_property_value WHERE entity_id = ? AND property = ? AND value = ? AND source_kind = ?
                  AND asset_id IS NOT DISTINCT FROM ? AND retracted_at IS NULL LIMIT 1""",
                String.class, entityId, property, json(value), src.kind(), src.assetId());
        if (!same.isEmpty()) {
            return same.get(0);
        }
        String id = Ids.next("PV");
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO gr_property_value (id, org_id, entity_id, property, value, source_kind, asset_id, asset_org_id, segment_id,
                  mention_id, reliability, credibility, note, asserted_by, asserted_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, orgId, entityId, property, json(value), src.kind(), src.assetId(), src.assetOrgId(), src.segmentId(),
                src.mentionId(), src.reliability(), src.credibility(), src.note(), src.assertedBy(), Sql.ts(now), Sql.ts(now));
        return id;
    }

    /** 撤回一个值（保留记录）。@return 所属实体；值不存在或已撤回时返回 null */
    public String retract(String id, String by, String reason) {
        List<String> e = jdbc.queryForList("""
                UPDATE gr_property_value SET retracted_at = ?, retracted_by = ?, retract_reason = ?
                WHERE id = ? AND retracted_at IS NULL RETURNING entity_id""",
                String.class, Sql.ts(clock.instant()), by, clip(reason), id);
        return e.isEmpty() ? null : e.get(0);
    }

    /** 撤回某实体某属性的全部有效值（分析员在编辑中删掉了这个属性）。 */
    public int retractProperty(String entityId, String property, String by, String reason) {
        return jdbc.update("""
                UPDATE gr_property_value SET retracted_at = ?, retracted_by = ?, retract_reason = ?
                WHERE entity_id = ? AND property = ? AND retracted_at IS NULL""",
                Sql.ts(clock.instant()), by, clip(reason), entityId, property);
    }

    /** 分析员在编辑中改了某属性的值：之前人工录入（含启用前已有）的值由新值取代；模型抽取等其他来源的值保留。 */
    public int retractHuman(String entityId, String property, String by, String reason) {
        return jdbc.update("""
                UPDATE gr_property_value SET retracted_at = ?, retracted_by = ?, retract_reason = ?
                WHERE entity_id = ? AND property = ? AND source_kind IN ('manual', 'legacy') AND retracted_at IS NULL""",
                Sql.ts(clock.instant()), by, clip(reason), entityId, property);
    }

    /**
     * 重新处理后写入新的抽取值时：同一素材的旧任务（提及已被取代）对同一实体、同一属性给出的不同值撤回。
     * 新结果没给的值不撤回（模型输出有波动，漏掉不等于否定），由分析员按需撤回。@return 撤回的个数
     */
    public int supersedeExtracted(String entityId, String property, String assetId, Object value, String reason) {
        return jdbc.update("""
                UPDATE gr_property_value SET retracted_at = ?, retracted_by = 'system', retract_reason = ?
                WHERE entity_id = ? AND property = ? AND source_kind = 'extracted' AND asset_id = ? AND value <> ? AND retracted_at IS NULL
                  AND mention_id IN (SELECT id FROM da_mention WHERE asset_id = ? AND superseded_by IS NOT NULL)""",
                Sql.ts(clock.instant()), clip(reason), entityId, property, assetId, json(value), assetId);
    }

    /**
     * 显示值：每个属性取排名第一的有效值。
     */
    public Map<String, Object> project(String entityId) {
        Map<String, Object> out = new LinkedHashMap<>();
        jdbc.query("SELECT DISTINCT ON (property) property, value::text AS v FROM gr_property_value WHERE entity_id = ? AND retracted_at IS NULL"
                        + " ORDER BY property, " + RANK,
                rs -> {
                    out.put(rs.getString("property"), Sql.parse(rs.getString("v")));
                }, entityId);
        return out;
    }

    /** 把显示值写回实体（不改版本号，由调用方决定是否记版本）。@return 显示值是否变化 */
    public boolean writeProjection(String entityId, Map<String, Object> current) {
        Map<String, Object> projected = project(entityId);
        if (Objects.equals(projected, current)) {
            return false;
        }
        jdbc.update("UPDATE gr_entity SET properties = ? WHERE id = ?", Sql.jsonb(projected), entityId);
        syncGeo(entityId, projected.get("coordinates"));
        return true;
    }

    /**
     * 坐标属性（原文坐标，模型服务已核对出自原文并解析）写到实体坐标上，来源记为 text。人工填写的坐标不覆盖；
     * 原文坐标优先于地名库。坐标属性撤回后，来自它的坐标一并清除，等地名库重新检查。
     */
    void syncGeo(String entityId, Object coordinates) {
        if (coordinates instanceof Map<?, ?> c && c.get("lat") instanceof Number lat && c.get("lng") instanceof Number lng
                && Math.abs(lat.doubleValue()) <= 90 && Math.abs(lng.doubleValue()) <= 180) {
            Double prec = c.get("precision_km") instanceof Number n && n.doubleValue() > 0 && n.doubleValue() <= 1000 ? n.doubleValue() : null;
            jdbc.update("""
                    UPDATE gr_entity SET lat = ?, lng = ?, geo_source = 'text', geo_precision_km = ?, geo_ref = NULL
                    WHERE id = ? AND (geo_source IS NULL OR geo_source IN ('gazetteer', 'text'))""",
                    lat.doubleValue(), lng.doubleValue(), prec, entityId);
        } else {
            jdbc.update("""
                    UPDATE gr_entity SET lat = NULL, lng = NULL, geo_source = NULL, geo_precision_km = NULL, geo_checked = NULL
                    WHERE id = ? AND geo_source = 'text'""", entityId);
        }
    }

    /** 有冲突的属性：属性 → 不同取值的个数（大于 1）。 */
    public Map<String, Integer> conflicts(String entityId) {
        Map<String, Integer> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT property, count(DISTINCT value) AS n FROM gr_property_value WHERE entity_id = ? AND retracted_at IS NULL
                GROUP BY property HAVING count(DISTINCT value) > 1 ORDER BY property""",
                rs -> {
                    out.put(rs.getString("property"), rs.getInt("n"));
                }, entityId);
        return out;
    }

    /** 实体的全部属性值（按属性、排名），标出哪个是显示值。 */
    public List<Map<String, Object>> list(String entityId, boolean includeRetracted) {
        Set<String> shown = new LinkedHashSet<>(jdbc.queryForList(
                "SELECT DISTINCT ON (property) id FROM gr_property_value WHERE entity_id = ? AND retracted_at IS NULL ORDER BY property, " + RANK,
                String.class, entityId));
        List<Map<String, Object>> out = new ArrayList<>();
        jdbc.query("SELECT *, value::text AS v FROM gr_property_value WHERE entity_id = ?"
                        + (includeRetracted ? "" : " AND retracted_at IS NULL")
                        + " ORDER BY property, (retracted_at IS NOT NULL), " + RANK + " LIMIT 500",
                rs -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    String id = rs.getString("id");
                    m.put("id", id);
                    m.put("entity_id", rs.getString("entity_id"));
                    m.put("property", rs.getString("property"));
                    m.put("value", Sql.parse(rs.getString("v")));
                    m.put("source_kind", rs.getString("source_kind"));
                    m.put("asset_id", rs.getString("asset_id"));
                    m.put("segment_id", rs.getString("segment_id"));
                    m.put("reliability", rs.getString("reliability"));
                    m.put("credibility", Sql.integer(rs, "credibility"));
                    m.put("note", rs.getString("note"));
                    m.put("asserted_by", rs.getString("asserted_by"));
                    m.put("asserted_at", Sql.iso(rs, "asserted_at"));
                    m.put("merged_from", rs.getString("merged_from"));
                    m.put("retracted_at", Sql.iso(rs, "retracted_at"));
                    m.put("retracted_by", rs.getString("retracted_by"));
                    m.put("retract_reason", rs.getString("retract_reason"));
                    m.put("displayed", shown.contains(id));
                    out.add(m);
                }, entityId);
        return out;
    }

    /** 合并：被合并实体的有效值复制到保留实体（记来源实体、原值和合并记录）。@return 复制的条数 */
    public int copyForMerge(String keepId, String mergedId, String mergeLogId) {
        return jdbc.update("""
                INSERT INTO gr_property_value (id, org_id, entity_id, property, value, source_kind, asset_id, asset_org_id, segment_id,
                  mention_id, reliability, credibility, note, asserted_by, asserted_at, merged_from, copied_from, merge_log_id, created_at)
                SELECT 'PVM' || substr(md5(? || '|' || id), 1, 24), org_id, ?, property, value, source_kind, asset_id, asset_org_id, segment_id,
                  mention_id, reliability, credibility, note, asserted_by, asserted_at, ?, id, ?, ?
                FROM gr_property_value WHERE entity_id = ? AND retracted_at IS NULL""",
                mergeLogId, keepId, mergedId, mergeLogId, Sql.ts(clock.instant()), mergedId);
    }

    /** 拆分：合并时复制到保留实体的值删除（原值仍在被合并实体上）。 */
    public int removeMergeCopies(String keepId, String mergeLogId) {
        return jdbc.update("DELETE FROM gr_property_value WHERE entity_id = ? AND merge_log_id = ?", keepId, mergeLogId);
    }

    private static String clip(String s) {
        return s == null ? null : s.length() > 500 ? s.substring(0, 500) : s;
    }
}
