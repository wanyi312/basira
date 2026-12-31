package com.basira.data.graph;

import com.basira.data.domain.DataErrors;
import com.basira.data.event.DataEvents;
import com.basira.data.ontology.Ontology;
import com.basira.data.ontology.OntologyStore;
import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.core.text.MatchKeys;
import com.basira.sdk.event.EventPublisher;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 图谱写入（《数据知识服务详细设计》5.2 图谱）：批量变更、提升为可信、合并实体。
 * 每次修改都按本体校验、比对 {@code expected_version}、记录版本，并在同一事务中发出事件。
 */
public class GraphService {

    static final String PROMOTE = "data.graph:promote";
    private static final Set<String> ENTITY_STATES = Set.of("active", "dormant", "denied");
    private static final Set<String> RELATION_STATES = Set.of("system_discovered", "pending_confirmation",
            "analyst_confirmed", "denied", "expired", "revoked");
    private static final Set<String> RELATION_INACTIVE = Set.of("denied", "expired", "revoked");
    private static final Set<String> ORIGINS = Set.of("EXTRACTED", "REFERENCE", "MANUAL");
    private static final Set<String> FAMILIES = Set.of("sigint", "osint", "air_picture");
    private static final int MAX_OBJECTS = 1000;

    private final JdbcTemplate jdbc;
    private final GraphRows rows;
    private final OntologyStore ontology;
    private final EventPublisher events;
    private final Clock clock;
    private final PropertyValues props;

    public GraphService(JdbcTemplate jdbc, GraphRows rows, OntologyStore ontology, EventPublisher events, Clock clock,
                        PropertyValues props) {
        this.props = props;
        this.jdbc = jdbc;
        this.rows = rows;
        this.ontology = ontology;
        this.events = events;
        this.clock = clock;
    }

    /** 一次变更的上下文：新对象的临时引用、变更清单。 */
    private final class Batch {
        final BasiraContext ctx;
        final Ontology onto;
        final String reason;
        final String approvalId;
        final boolean curated;
        /** 属性值的录入人：业务服务代分析员写入时传入分析员，否则为调用方身份。 */
        String assertedBy;
        final Map<String, String> entityRefs = new HashMap<>();
        final Map<String, String> relationRefs = new HashMap<>();
        final List<Map<String, Object>> changed = new ArrayList<>();
        final List<String> evidence = new ArrayList<>();
        final Instant now = clock.instant();

        Batch(BasiraContext ctx, Ontology onto, String reason, String approvalId, boolean curated) {
            this.ctx = ctx;
            this.onto = onto;
            this.reason = reason;
            this.approvalId = approvalId;
            this.curated = curated;
        }
    }

    // ================================================================ 批量变更

    /** {@code POST /graph/changes}：实体、关系、证据，一个事务完成；任何一项不通过整批拒绝。 */
    @Transactional
    public Map<String, Object> changes(Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        String reason = requireText(in, "reason", 500);
        String approvalId = text(in.get("approval_id"), 40);
        List<Map<String, Object>> entities = list(in, "entities");
        List<Map<String, Object>> relations = list(in, "relations");
        List<Map<String, Object>> evidence = list(in, "evidence");
        if (entities.size() + relations.size() + evidence.size() > MAX_OBJECTS) {
            throw bad("too many objects");
        }
        boolean curated = Boolean.TRUE.equals(in.get("curated"));
        if (curated && !Guard.isPublic(ctx)) {
            throw bad("curated");
        }
        Batch b = new Batch(ctx, ontology.current(), reason, approvalId, curated);
        String by = text(in.get("asserted_by"), 64);
        b.assertedBy = by != null ? by : ctx.actorId();
        List<Map<String, Object>> outEntities = new ArrayList<>();
        for (Map<String, Object> e : entities) {
            outEntities.add(upsertEntity(b, e));
        }
        List<Map<String, Object>> pvIn = list(in, "property_values");
        List<Map<String, Object>> pvRetract = list(in, "retract_property_values");
        if (pvIn.size() + pvRetract.size() > MAX_OBJECTS) {
            throw bad("too many property values");
        }
        Map<String, Object> pvOut = propertyValues(b, pvIn, pvRetract);
        List<Map<String, Object>> outRelations = new ArrayList<>();
        for (Map<String, Object> r : relations) {
            outRelations.add(upsertRelation(b, r));
        }
        for (Map<String, Object> ev : evidence) {
            b.evidence.add(insertEvidence(b, ev));
        }
        for (Map<String, Object> mv : list(in, "move_evidence")) {
            moveEvidence(b, mv, reason);
        }
        rows.graphChanged(b.changed, b.evidence, reason);
        rows.basisChanged(b.changed, Set.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entities", outEntities);
        out.put("relations", outRelations);
        out.put("evidence_ids", b.evidence);
        out.putAll(pvOut);
        return out;
    }

    // ================================================================ 属性值（按来源保存，评审 R5-P04）

    /**
     * 新增属性值（{@code property_values}）和撤回属性值（{@code retract_property_values}），之后重算受影响实体的显示值，
     * 显示值变化时实体记一个版本。来源类别 manual（分析员）或 extracted（模型抽取，融合写入）：抽取的值不符合本体时跳过，
     * 不让整批被拒绝；人工录入的值不符合本体时整批拒绝。
     */
    private Map<String, Object> propertyValues(Batch b, List<Map<String, Object>> add, List<Map<String, Object>> retract) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (add.isEmpty() && retract.isEmpty()) {
            return out;
        }
        Map<String, Map<String, Object>> touched = new LinkedHashMap<>();
        List<String> ids = new ArrayList<>();
        int skipped = 0;
        for (Map<String, Object> pv : add) {
            String eid = entityRef(b, pv.get("entity"));
            String kind = pv.get("kind") == null ? "manual" : String.valueOf(pv.get("kind"));
            if (!Set.of("manual", "extracted").contains(kind)) {
                throw bad("property_values.kind");
            }
            boolean lenient = "extracted".equals(kind);
            Map<String, Object> e = touched.get(eid);
            if (e == null && lenient) {
                // 抽取值写不进的实体（其他组织、已合并、可信层没有审批）跳过，不让融合整批失败
                Map<String, Object> o = rows.entity(eid, false);
                if (o == null || !b.ctx.orgId().equals(o.get("org_id")) || "merged".equals(o.get("state"))
                        || ("TRUSTED".equals(o.get("tier")) && b.approvalId == null)) {
                    skipped++;
                    continue;
                }
            }
            if (e == null) {
                e = writableEntity(b, eid);
                touched.put(eid, e);
            }
            String property = requireText(pv, "property", 64);
            Object value = pv.get("value");
            Ontology.Property def = b.onto.properties((String) e.get("type")).get(property);
            try {
                if (value == null || def == null || def.strongIdentifier()) {
                    throw bad("property_values.property");
                }
                b.onto.checkProperties((String) e.get("type"), Map.of(property, value));
            } catch (BasiraException ex) {
                if (lenient) {
                    skipped++;
                    continue;
                }
                throw ex;
            }
            String assetId = text(pv.get("asset_id"), 40);
            String assetOrg = null;
            if (assetId != null) {
                List<String> org = jdbc.queryForList("SELECT org_id FROM da_asset WHERE id = ?", String.class, assetId);
                if (org.isEmpty() || !(b.ctx.orgId().equals(org.get(0)) || "PUBLIC".equals(org.get(0)))) { // 公共组织自己融合时 Set.of 会因重复元素抛错
                    throw bad("property_values.asset_id");
                }
                assetOrg = org.get(0);
            }
            String reliability = text(pv.get("reliability"), 1);
            if (reliability != null && !"ABCDEF".contains(reliability)) {
                throw bad("property_values.reliability");
            }
            Integer credibility = intOrNull(pv.get("credibility"));
            if (credibility != null && (credibility < 1 || credibility > 6)) {
                throw bad("property_values.credibility");
            }
            ids.add(props.add(b.ctx.orgId(), eid, property, value, new PropertyValues.Source(kind, assetId, assetOrg,
                    text(pv.get("segment_id"), 40), lenient ? text(pv.get("mention_id"), 40) : null, reliability, credibility,
                    text(pv.get("note"), 500), b.assertedBy)));
            if (lenient && assetId != null) {
                props.supersedeExtracted(eid, property, assetId, value, "重新处理，新结果给出了不同的值");
            }
        }
        List<String> retracted = new ArrayList<>();
        for (Map<String, Object> r : retract) {
            String id = requireText(r, "id", 40);
            List<String> owner = jdbc.queryForList("SELECT entity_id FROM gr_property_value WHERE id = ?", String.class, id);
            if (owner.isEmpty()) {
                throw GraphRows.notFound();
            }
            touched.computeIfAbsent(owner.get(0), x -> writableEntity(b, x));
            String why = text(r.get("reason"), 500);
            if (props.retract(id, b.assertedBy, why != null ? why : b.reason) != null) {
                retracted.add(id);
            }
        }
        for (Map.Entry<String, Map<String, Object>> t : touched.entrySet()) {
            reproject(b, t.getKey(), t.getValue());
        }
        out.put("property_value_ids", ids);
        out.put("retracted_property_value_ids", retracted);
        if (skipped > 0) {
            out.put("property_values_skipped", skipped);
        }
        return out;
    }

    /** 可以修改属性值的实体：本组织、未合并；可信层需要审批。 */
    private Map<String, Object> writableEntity(Batch b, String id) {
        Map<String, Object> e = own(b.ctx, "entity", id);
        if ("merged".equals(e.get("state"))) {
            throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.merged", id));
        }
        requireApprovalIfTrusted(b, e);
        return e;
    }

    /** 重算显示值；变化时实体记一个版本。 */
    @SuppressWarnings("unchecked")
    private void reproject(Batch b, String entityId, Map<String, Object> before) {
        Map<String, Object> current = rows.entity(entityId, false);
        if (props.writeProjection(entityId, (Map<String, Object>) current.get("properties"))) {
            finish(b, "entity", entityId, current);
        }
    }

    /** 实体的属性值（按来源）。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> propertyValues(String entityId, boolean includeRetracted) {
        Guard.dataOrg();
        if (rows.entity(entityId, false) == null) {
            throw GraphRows.notFound();
        }
        return props.list(entityId, includeRetracted);
    }

    private Map<String, Object> upsertEntity(Batch b, Map<String, Object> in) {
        String id = text(in.get("id"), 40);
        String ref = text(in.get("ref"), 64);
        Map<String, Object> before = null;
        if (id != null) {
            before = own(b.ctx, "entity", id);
            checkVersion(in, before);
            if ("merged".equals(before.get("state"))) {
                throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.merged", id));
            }
            requireApprovalIfTrusted(b, before);
        } else if (ref == null || b.entityRefs.containsKey(ref)) {
            throw bad("entities.ref");
        }
        Map<String, Object> f = new LinkedHashMap<>();
        String type = (String) pick(in, before, "type");
        if (type == null) {
            throw bad("entities.type");
        }
        f.put("type", b.onto.entityTypeForWrite(type));
        String label = before == null || in.containsKey("label") ? requireText(in, "label", 500) : (String) before.get("label");
        f.put("label", label);
        List<String> aliases = strings(pick(in, before, "aliases"));
        Map<String, String> identifiers = stringMap(pick(in, before, "identifiers"));
        Map<String, Object> properties = objectMap(pick(in, before, "properties"));
        // 识别码先归一化（去空格、连字符，大写）再按本体格式校验
        Map<String, String> normalizedIds = new LinkedHashMap<>();
        identifiers.forEach((k, v) -> normalizedIds.put(k, MatchKeys.normalizeIdentifier(v)));
        b.onto.checkIdentifiers((String) f.get("type"), normalizedIds);
        b.onto.checkProperties((String) f.get("type"), properties);
        f.put("aliases", aliases);
        f.put("identifiers", normalizedIds);
        f.put("properties", properties);
        f.put("match_keys", new ArrayList<>(MatchKeys.keys(label, aliases, normalizedIds)));
        requireUniqueIdentifiers(b, id, before, strings(f.get("match_keys")));
        String publicId = (String) pick(in, before, "public_entity_id");
        if (publicId != null) {
            if (Guard.isPublic(b.ctx)) {
                throw bad("public_entity_id");
            }
            Map<String, Object> pub = rows.entity(publicId, false);
            if (pub == null || !"PUBLIC".equals(pub.get("org_id")) || "merged".equals(pub.get("state"))) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.graph.public_entity", publicId));
            }
        }
        f.put("public_entity_id", publicId);
        String origin = (String) pick(in, before, "origin");
        origin = origin == null ? "EXTRACTED" : origin;
        if (!ORIGINS.contains(origin)) {
            throw bad("origin");
        }
        f.put("origin", origin);
        String state = (String) pick(in, before, "state");
        state = state == null ? "active" : state;
        if (!ENTITY_STATES.contains(state)) {
            throw bad("state");
        }
        f.put("state", state);
        Object geo = pick(in, before, "geo");
        Double lat = null;
        Double lng = null;
        String geoSource = null;
        Double geoPrecision = null;
        String geoRef = null;
        if (geo instanceof Map<?, ?> g) {
            lat = num(g.get("lat"));
            lng = num(g.get("lng"));
            if (lat == null || lng == null || Math.abs(lat) > 90 || Math.abs(lng) > 180) {
                throw bad("geo");
            }
            // 来源缺省为人工填写；选自地名库的要给出记录，精度取记录的精度
            geoSource = g.get("source") == null ? "manual" : String.valueOf(g.get("source"));
            if (!GEO_SOURCES.contains(geoSource)) {
                throw bad("geo.source");
            }
            geoPrecision = num(g.get("precision_km"));
            if (geoPrecision != null && (geoPrecision <= 0 || geoPrecision > 1000)) {
                throw bad("geo.precision_km");
            }
            if ("gazetteer".equals(geoSource)) {
                geoRef = text(g.get("ref"), 24);
                if (in.containsKey("geo")) {
                    // 新选的地名库记录：坐标、精度以地名库为准
                    com.basira.data.geo.Gazetteer.Place p = geoRef == null || gazetteer == null ? null : gazetteer.get(geoRef);
                    if (p == null) {
                        throw bad("geo.ref");
                    }
                    lat = p.lat();
                    lng = p.lng();
                    geoPrecision = p.precisionKm();
                }
            }
        }
        f.put("lat", lat);
        f.put("lng", lng);
        f.put("machine_confidence", confidence(pick(in, before, "machine_confidence")));
        Integer rating = intOrNull(pick(in, before, "analyst_rating"));
        if (rating != null && (rating < 1 || rating > 6)) {
            throw bad("analyst_rating");
        }
        f.put("analyst_rating", rating);
        f.put("first_seen", time(pick(in, before, "first_seen")));
        f.put("last_seen", time(pick(in, before, "last_seen")));
        boolean curated = b.curated || (before != null && Boolean.TRUE.equals(before.get("curated")));

        String entityId = id != null ? id : Ids.next("ENT");
        if (before == null) {
            jdbc.update("""
                    INSERT INTO gr_entity (id, org_id, type, ontology_version, label, aliases, match_keys, identifiers, properties,
                      public_entity_id, origin, curated, lat, lng, geo_source, geo_precision_km, geo_ref, tier, state, machine_confidence,
                      analyst_rating, first_seen, last_seen, version, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CANDIDATE', ?, ?, ?, ?, ?, 1, ?, ?)""",
                    entityId, b.ctx.orgId(), f.get("type"), b.onto.version(), label, Sql.array(aliases),
                    Sql.array(strings(f.get("match_keys"))), Sql.jsonb(normalizedIds), Sql.jsonb(properties), publicId,
                    origin, curated, lat, lng, geoSource, geoPrecision, geoRef, state, f.get("machine_confidence"), rating, Sql.ts((Instant) f.get("first_seen")),
                    Sql.ts((Instant) f.get("last_seen")), Sql.ts(b.now), Sql.ts(b.now));
            b.entityRefs.put(ref, entityId);
        } else {
            jdbc.update("""
                    UPDATE gr_entity SET type = ?, ontology_version = ?, label = ?, aliases = ?, match_keys = ?, identifiers = ?,
                      properties = ?, public_entity_id = ?, origin = ?, curated = ?, lat = ?, lng = ?, geo_source = ?,
                      geo_precision_km = ?, geo_ref = ?, geo_checked = CASE WHEN ? THEN NULL ELSE geo_checked END, state = ?,
                      machine_confidence = ?, analyst_rating = ?, first_seen = ?, last_seen = ?, updated_at = ?
                    WHERE id = ?""",
                    f.get("type"), b.onto.version(), label, Sql.array(aliases), Sql.array(strings(f.get("match_keys"))),
                    Sql.jsonb(normalizedIds), Sql.jsonb(properties), publicId, origin, curated, lat, lng, geoSource, geoPrecision, geoRef,
                    in.containsKey("geo"), state,
                    f.get("machine_confidence"), rating, Sql.ts((Instant) f.get("first_seen")),
                    Sql.ts((Instant) f.get("last_seen")), Sql.ts(b.now), entityId);
            if (ref != null) {
                b.entityRefs.put(ref, entityId);
            }
        }
        if (before == null || in.containsKey("properties")) {
            syncEditedProperties(b, entityId, before == null ? Map.of() : objectMap(before.get("properties")), properties);
        }
        return finish(b, "entity", entityId, before);
    }

    /**
     * 编辑实体时整份给出的属性（兼容原接口）按差异记为属性值：改动的属性记一条人工录入的值，取代之前人工录入的值；
     * 删掉的属性撤回其全部值。不再整体覆盖：模型抽取等其他来源的值保留，显示值按规则重新计算。
     */
    private void syncEditedProperties(Batch b, String entityId, Map<String, Object> was, Map<String, Object> now) {
        for (Map.Entry<String, Object> e : now.entrySet()) {
            if (e.getValue() != null && !Objects.equals(e.getValue(), was.get(e.getKey()))) {
                props.retractHuman(entityId, e.getKey(), b.assertedBy, b.reason);
                props.add(b.ctx.orgId(), entityId, e.getKey(), e.getValue(),
                        new PropertyValues.Source("manual", null, null, null, null, null, null, null, b.assertedBy));
            }
        }
        for (String k : was.keySet()) {
            if (now.get(k) == null) {
                props.retractProperty(entityId, k, b.assertedBy, b.reason);
            }
        }
        props.writeProjection(entityId, now);
    }

    private Map<String, Object> upsertRelation(Batch b, Map<String, Object> in) {
        String id = text(in.get("id"), 40);
        String ref = text(in.get("ref"), 64);
        Map<String, Object> before = null;
        if (id != null) {
            before = own(b.ctx, "relation", id);
            checkVersion(in, before);
            requireApprovalIfTrusted(b, before);
        } else if (ref == null || b.relationRefs.containsKey(ref)) {
            throw bad("relations.ref");
        }
        String source;
        String target;
        String type;
        boolean temporal;
        boolean symmetric = false;
        if (before == null) {
            source = entityRef(b, in.get("source"));
            target = entityRef(b, in.get("target"));
            if (source.equals(target)) {
                throw bad("relations.source/target");
            }
            Map<String, Object> s = endpoint(source);
            Map<String, Object> t = endpoint(target);
            Ontology.RelationRef rr = b.onto.relation(requireText(in, "type", 32), (String) s.get("type"), (String) t.get("type"));
            type = rr.type().code();
            temporal = rr.type().temporal();
            if (rr.swap()) {
                String x = source;
                source = target;
                target = x;
            }
            symmetric = rr.type().symmetric();
            if (rr.type().symmetric() && source.compareTo(target) > 0) {
                String x = source;
                source = target;
                target = x;
            }
            // 同一对实体、同一类型的有效关系只保留一条（第 3 批实测第 27 项，评审 Z50）：融合按图查询（Neo4j 投影有几秒延迟）
            // 判断是否已有关系，两份素材几秒内先后融合时都查不到，各建一条。这里按“组织 + 类型 + 两端”加事务锁后在库中复查，
            // 已有就沿用（证据挂到已有关系上），不新建
            if (in.get("adopted_from") == null) {
                jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))",
                        "gr_relation|" + b.ctx.orgId() + "|" + type + "|" + source + "|" + target);
                // 否决记忆（评审 Z49、R5-P08）：机器发现的关系如果曾被否决，证据挂到被否决的那条上（保留“又有人这么说”），
                // 不再新建一条候选让它“复活”；分析员手工新建的不受影响
                boolean machine = "system_discovered".equals(in.get("state"));
                List<String> existing = jdbc.queryForList("""
                        SELECT id FROM gr_relation WHERE org_id = ? AND type = ? AND source_entity_id = ? AND target_entity_id = ?
                          AND (state NOT IN ('denied', 'expired', 'revoked') OR (state = 'denied' AND ?))
                        ORDER BY (state = 'denied'), created_at LIMIT 1""",
                        String.class, b.ctx.orgId(), type, source, target, machine);
                if (!existing.isEmpty()) {
                    String found = existing.get(0);
                    if (ref != null) {
                        b.relationRefs.put(ref, found);
                    }
                    Map<String, Object> cur = rows.relation(found, false);
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("id", found);
                    out.put("version", cur == null ? null : cur.get("version"));
                    out.put("changed", false);
                    out.put("existing", true);
                    if (cur != null && "denied".equals(cur.get("state"))) {
                        out.put("denied", true);
                    }
                    return out;
                }
            }
        } else {
            if (in.containsKey("source") || in.containsKey("target") || in.containsKey("type")) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.graph.relation_immutable"));
            }
            source = (String) before.get("source_entity_id");
            target = (String) before.get("target_entity_id");
            type = (String) before.get("type");
            Map<String, Object> s = endpoint(source);
            Map<String, Object> t = endpoint(target);
            Ontology.RelationRef rr = b.onto.relation(type, (String) s.get("type"), (String) t.get("type"));
            temporal = rr.type().temporal();
        }
        Instant validFrom = time(pick(in, before, "valid_from"));
        Instant validTo = time(pick(in, before, "valid_to"));
        if (!temporal && (validFrom != null || validTo != null)) {
            throw new BasiraException(DataErrors.ONTOLOGY_VIOLATION, Msg.of("data.ontology.temporal", type));
        }
        if (validFrom != null && validTo != null && validTo.isBefore(validFrom)) {
            throw bad("valid_to");
        }
        String state = (String) pick(in, before, "state");
        state = state == null ? "system_discovered" : state;
        boolean keepVerified = before != null && "verified".equals(before.get("state")) && !in.containsKey("state");
        if (!keepVerified && !RELATION_STATES.contains(state)) {
            throw bad("state");
        }
        String strength = (String) pick(in, before, "corroboration_strength");
        String reliability = (String) pick(in, before, "admiralty_reliability");
        String credibility = (String) pick(in, before, "admiralty_credibility");
        if ((strength != null && !Set.of("weak", "mid", "strong").contains(strength))
                || (reliability != null && !reliability.matches("[A-F]"))
                || (credibility != null && !credibility.matches("[1-6]"))) {
            throw bad("corroboration_strength/admiralty");
        }
        String adopted = (String) pick(in, before, "adopted_from");
        if (adopted != null && before == null) {
            Map<String, Object> pub = rows.relation(adopted, false);
            if (Guard.isPublic(b.ctx) || pub == null || !"PUBLIC".equals(pub.get("org_id"))) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.graph.adopted_from", adopted));
            }
        }
        String description = text(pick(in, before, "description"), 4000);
        Float conf = confidence(pick(in, before, "machine_confidence"));
        Instant first = time(pick(in, before, "first_seen"));
        Instant last = time(pick(in, before, "last_seen"));
        boolean curated = b.curated || (before != null && Boolean.TRUE.equals(before.get("curated")));
        String relId = id != null ? id : Ids.next("REL");
        if (before == null) {
            jdbc.update("""
                    INSERT INTO gr_relation (id, org_id, source_entity_id, target_entity_id, type, ontology_version, valid_from,
                      valid_to, description, tier, state, machine_confidence, corroboration_strength, admiralty_reliability,
                      admiralty_credibility, first_seen, last_seen, adopted_from, curated, version, created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'CANDIDATE', ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)""",
                    relId, b.ctx.orgId(), source, target, type, b.onto.version(), Sql.ts(validFrom), Sql.ts(validTo),
                    description, state, conf, strength, reliability, credibility, Sql.ts(first), Sql.ts(last), adopted,
                    curated, Sql.ts(b.now), Sql.ts(b.now));
            b.relationRefs.put(ref, relId);
            Map<String, Object> out = finish(b, "relation", relId, null);
            if (temporal && !symmetric && validTo == null) {
                // 有时效的关系（评审 Z48、R5-P05）：同一主体已有同类型、仍有效（没有结束时间）、指向其他对象的关系时，
                // 提示“可能已变更”（例如隶属从 A 换到 B），由分析员决定是否给旧关系填上结束时间；不自动结束
                List<String> older = jdbc.queryForList("""
                        SELECT id FROM gr_relation WHERE org_id = ? AND type = ? AND source_entity_id = ? AND target_entity_id <> ?
                          AND id <> ? AND valid_to IS NULL AND state NOT IN ('denied', 'expired', 'revoked') ORDER BY created_at LIMIT 20""",
                        String.class, b.ctx.orgId(), type, source, target, relId);
                if (!older.isEmpty()) {
                    out.put("possibly_changed", older);
                }
            }
            return out;
        } else {
            jdbc.update("""
                    UPDATE gr_relation SET ontology_version = ?, valid_from = ?, valid_to = ?, description = ?, state = ?,
                      machine_confidence = ?, corroboration_strength = ?, admiralty_reliability = ?, admiralty_credibility = ?,
                      first_seen = ?, last_seen = ?, curated = ?, updated_at = ?
                    WHERE id = ?""", b.onto.version(), Sql.ts(validFrom), Sql.ts(validTo), description,
                    keepVerified ? "verified" : state, conf, strength, reliability, credibility, Sql.ts(first), Sql.ts(last),
                    curated, Sql.ts(b.now), relId);
            if (ref != null) {
                b.relationRefs.put(ref, relId);
            }
        }
        return finish(b, "relation", relId, before);
    }

    /** 写入后：没有实际变化时不升版本；否则版本 +1 并记录。返回 {ref, id, version}。 */
    private static final Set<String> GEO_SOURCES = Set.of("manual", "text", "gazetteer");

    private com.basira.data.geo.Gazetteer gazetteer;

    public void setGazetteer(com.basira.data.geo.Gazetteer gazetteer) {
        this.gazetteer = gazetteer;
    }

    /** 实体的地名库候选（按名称、别名匹配），以及能否自动采用。 */
    public Map<String, Object> geoCandidates(String entityId) {
        Guard.dataOrg();
        Map<String, Object> e = rows.object("entity", entityId, false);
        if (e == null) {
            throw new BasiraException(DataErrors.OBJECT_NOT_FOUND);
        }
        List<com.basira.data.geo.Gazetteer.Place> c = gazetteer == null ? List.of() : gazetteer.candidates(strings(e.get("match_keys")));
        com.basira.data.geo.Gazetteer.Place pick = c.isEmpty() ? null : com.basira.data.geo.Gazetteer.pick(c,
                ontology.current().isA(String.valueOf(e.get("type")), "facility"), gazetteer.globals(c));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entity_id", entityId);
        out.put("geo", e.get("geo"));
        out.put("candidates", c.stream().limit(com.basira.data.geo.Gazetteer.MAX_CANDIDATES).map(com.basira.data.geo.Gazetteer.Place::view)
                .toList());
        out.put("auto", pick == null ? null : pick.id());
        return out;
    }

    /**
     * 地名库自动采用（后台任务，以本服务身份在实体所在组织执行）：实体还没有坐标、候选能确定为同一个地方时写入，
     * 来源记为 gazetteer。返回是否写入。
     */
    @Transactional
    public boolean fillGeoFromGazetteer(String entityId) {
        return fillGeoFromGazetteer(entityId, gazetteer == null ? null : gazetteer.version());
    }

    /**
     * 复核自动采用的坐标（地名库或规则更新后）：仍选中同一条记录的只更新复核标记；不再成立的清除坐标（记版本），
     * 之后由自动采用重新检查。人工选择、人工填写的坐标不在复核范围内。返回是否清除。
     */
    @Transactional
    public boolean recheckAutoGeo(String entityId) {
        BasiraContext ctx = Guard.write();
        Map<String, Object> before = rows.object("entity", entityId, true);
        String v = gazetteer == null ? null : gazetteer.version();
        if (before == null || v == null || !ctx.orgId().equals(before.get("org_id"))
                || !(before.get("geo") instanceof Map<?, ?> g) || !"gazetteer".equals(g.get("source"))) {
            return false;
        }
        Ontology onto = ontology.current();
        List<com.basira.data.geo.Gazetteer.Place> cands = gazetteer.candidates(strings(before.get("match_keys")));
        com.basira.data.geo.Gazetteer.Place p = cands.isEmpty() ? null
                : com.basira.data.geo.Gazetteer.pick(cands, onto.isA(String.valueOf(before.get("type")), "facility"), gazetteer.globals(cands));
        if (p != null && p.id().equals(g.get("ref"))) {
            jdbc.update("UPDATE gr_entity SET geo_checked = ? WHERE id = ?", "auto:" + v, entityId);
            return false;
        }
        Batch b = new Batch(ctx, onto, "gazetteer recheck", null, false);
        b.assertedBy = ctx.actorId();
        jdbc.update("""
                UPDATE gr_entity SET lat = NULL, lng = NULL, geo_source = NULL, geo_precision_km = NULL, geo_ref = NULL, geo_checked = NULL,
                  updated_at = ? WHERE id = ? AND geo_source = 'gazetteer'""", Sql.ts(b.now), entityId);
        finish(b, "entity", entityId, before);
        rows.graphChanged(b.changed, b.evidence, b.reason);
        return true;
    }

    private boolean fillGeoFromGazetteer(String entityId, String version) {
        BasiraContext ctx = Guard.write();
        Map<String, Object> before = rows.object("entity", entityId, true);
        if (before == null || before.get("geo") != null || gazetteer == null || !ctx.orgId().equals(before.get("org_id"))) {
            return false;
        }
        Ontology onto = ontology.current();
        List<com.basira.data.geo.Gazetteer.Place> cands = gazetteer.candidates(strings(before.get("match_keys")));
        com.basira.data.geo.Gazetteer.Place p = cands.isEmpty() ? null
                : com.basira.data.geo.Gazetteer.pick(cands, onto.isA(String.valueOf(before.get("type")), "facility"), gazetteer.globals(cands));
        if (p == null) {
            return false;
        }
        Batch b = new Batch(ctx, onto, "gazetteer " + p.id(), null, false);
        b.assertedBy = ctx.actorId();
        jdbc.update("UPDATE gr_entity SET lat = ?, lng = ?, geo_source = 'gazetteer', geo_precision_km = ?, geo_ref = ?, geo_checked = ?, "
                + "updated_at = ? WHERE id = ? AND lat IS NULL", p.lat(), p.lng(), p.precisionKm(), p.id(), "auto:" + version, Sql.ts(b.now),
                entityId);
        finish(b, "entity", entityId, before);
        rows.graphChanged(b.changed, b.evidence, b.reason);
        return true;
    }

    private Map<String, Object> finish(Batch b, String type, String id, Map<String, Object> before) {
        Map<String, Object> after = rows.object(type, id, false);
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> diff = before == null ? Map.of() : GraphRows.diff(before, after);
        if (before != null && diff.isEmpty()) {
            out.put("id", id);
            out.put("version", before.get("version"));
            out.put("changed", false);
            return out;
        }
        if (before != null) {
            jdbc.update("UPDATE " + table(type) + " SET version = version + 1 WHERE id = ?", id);
            after = rows.object(type, id, false);
        }
        rows.version(type, before, after, b.reason, b.approvalId);
        Map<String, Object> ref = GraphRows.ref(type, after);
        // 坐标、识别码变了：业务服务据此重新印证该实体的关系（doc/航迹参与交叉印证设计.md 11.6）
        if ("entity".equals(type) && (diff.containsKey("geo") || diff.containsKey("identifiers"))) {
            ref.put("corroboration_inputs", true);
        }
        b.changed.add(ref);
        out.put("id", id);
        out.put("version", after.get("version"));
        out.put("changed", true);
        return out;
    }

    private static final Set<String> EVIDENCE_KINDS = Set.of("machine", "manual", "speaker");

    private String insertEvidence(Batch b, Map<String, Object> in) {
        String relationId = in.get("relation") == null ? null : objectRef(b.relationRefs, in.get("relation"));
        String entityId = in.get("entity") == null ? null : objectRef(b.entityRefs, in.get("entity"));
        if ((relationId == null) == (entityId == null)) {
            throw bad("evidence.relation/entity");
        }
        own(b.ctx, relationId != null ? "relation" : "entity", relationId != null ? relationId : entityId);
        String assetId = requireText(in, "asset_id", 40);
        List<Object[]> asset = jdbc.query("SELECT org_id, captured_at, status FROM da_asset WHERE id = ?",
                (rs, i) -> new Object[] {rs.getString(1), Sql.instant(rs, "captured_at"), rs.getString(3)}, assetId);
        if (asset.isEmpty() || !Set.of("STORED", "PROCESSING", "PROCESSED", "FAILED", "ARCHIVED").contains((String) asset.get(0)[2])) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
        String segmentId = text(in.get("segment_id"), 40);
        String assertionId = text(in.get("assertion_id"), 40);
        if (segmentId != null && count("SELECT count(*) FROM da_segment WHERE id = ? AND asset_id = ?", segmentId, assetId) == 0) {
            throw bad("evidence.segment_id");
        }
        if (assertionId != null && count("SELECT count(*) FROM da_assertion WHERE id = ? AND asset_id = ?", assertionId, assetId) == 0) {
            throw bad("evidence.assertion_id");
        }
        String family = requireText(in, "source_family", 16);
        if (!FAMILIES.contains(family)) {
            throw bad("source_family");
        }
        Instant captured = in.get("captured_at") == null ? (Instant) asset.get(0)[1] : time(in.get("captured_at"));
        // 证据类别：machine（默认，机器处理融合写入）、manual（分析员手工添加）、speaker（说话人身份确认）
        String kind = in.get("kind") == null ? "machine" : String.valueOf(in.get("kind"));
        if (!EVIDENCE_KINDS.contains(kind)) {
            throw bad("evidence.kind");
        }
        String snippet = text(in.get("snippet"), 4000);
        // 来自断言的证据：片段与断言一致时沿用断言的原文核对结果（评审 Z38）；其他证据不适用
        Boolean verified = null;
        if (assertionId != null && snippet != null) {
            List<Boolean> v = jdbc.query("SELECT snippet_verified AND snippet = ? FROM da_assertion WHERE id = ?",
                    (rs, i) -> (Boolean) rs.getObject(1), snippet, assertionId);
            verified = v.isEmpty() || v.get(0) == null ? Boolean.FALSE : v.get(0);
        }
        // 手法标签：调用方给出的（分析员手工证据）优先，否则沿用断言的
        List<String> methods = com.basira.data.machine.MachineService.methodTags(in.get("method_tags"));
        if (methods.isEmpty() && assertionId != null && !in.containsKey("method_tags")) {
            methods = jdbc.query("SELECT method_tags FROM da_assertion WHERE id = ?", (rs, i) -> Sql.strings(rs, "method_tags"), assertionId)
                    .stream().findFirst().orElse(List.of());
        }
        String id = Ids.next("EVD");
        jdbc.update("""
                INSERT INTO gr_evidence (id, org_id, relation_id, entity_id, asset_id, asset_org_id, segment_id, assertion_id,
                  source_family, captured_at, snippet, created_at, kind, snippet_verified, method_tags)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, b.ctx.orgId(), relationId, entityId, assetId, asset.get(0)[0], segmentId, assertionId, family,
                Sql.ts(captured), snippet, Sql.ts(b.now), kind, verified, Sql.array(methods));
        widenSeen(relationId, entityId, captured);
        return id;
    }

    /**
     * 修改关系的端点或类型（评审 Z49、R5-P08）：只把本素材在原关系上的证据移到新关系（原证据作废、新关系上复制一份），
     * 原关系和其他素材的证据保持不变。原来的做法是否决原关系再新建，一次局部修正会把其他素材的证据一并否决。
     * 移过去的证据记为手工证据（分析员的判断），重新处理素材时不作废。
     * {@code {"from": {"id": 原关系}, "asset_id": 素材, "to": {"ref"|"id": 新关系}}}
     */
    private void moveEvidence(Batch b, Map<String, Object> in, String reason) {
        String from = objectRef(b.relationRefs, in.get("from"));
        String to = objectRef(b.relationRefs, in.get("to"));
        String assetId = requireText(in, "asset_id", 40);
        if (from.equals(to)) {
            throw bad("move_evidence.to");
        }
        Map<String, Object> before = own(b.ctx, "relation", from);
        own(b.ctx, "relation", to);
        String why = (reason.length() > 400 ? reason.substring(0, 400) : reason) + "（证据移到 " + to + "）";
        List<Map<String, Object>> moved = jdbc.queryForList("""
                UPDATE gr_evidence SET voided_at = ?, voided_by = ?, void_reason = ?
                WHERE relation_id = ? AND asset_id = ? AND voided_at IS NULL
                RETURNING asset_id, asset_org_id, segment_id, assertion_id, source_family, captured_at, snippet, kind, snippet_verified,
                  method_tags""",
                Sql.ts(b.now), b.ctx.actorId(), why, from, assetId);
        if (moved.isEmpty()) {
            throw bad("move_evidence.asset_id");
        }
        for (Map<String, Object> e : moved) {
            String id = Ids.next("EVD");
            jdbc.update("""
                    INSERT INTO gr_evidence (id, org_id, relation_id, entity_id, asset_id, asset_org_id, segment_id, assertion_id,
                      source_family, captured_at, snippet, created_at, kind, snippet_verified, method_tags)
                    VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    id, b.ctx.orgId(), to, e.get("asset_id"), e.get("asset_org_id"), e.get("segment_id"), e.get("assertion_id"),
                    e.get("source_family"), e.get("captured_at"), e.get("snippet"), Sql.ts(b.now), "manual", e.get("snippet_verified"),
                    e.get("method_tags"));
            widenSeen(to, null, ((java.sql.Timestamp) e.get("captured_at")).toInstant());
            b.evidence.add(id);
        }
        b.changed.add(GraphRows.ref("relation", before));
    }

    /**
     * 观测时间（评审 Z48）：证据的素材时间扩展对象的 first_seen/last_seen；关系的证据同时扩展两端实体。
     * 不升版本、不记版本快照（与依据指纹无关），只能变宽；不可见的对象（例如公共图谱的端点）由行级安全跳过。
     */
    private void widenSeen(String relationId, String entityId, Instant at) {
        String widen = " SET first_seen = least(coalesce(first_seen, ?), ?), last_seen = greatest(coalesce(last_seen, ?), ?) WHERE ";
        Object t = Sql.ts(at);
        if (relationId != null) {
            jdbc.update("UPDATE gr_relation" + widen + "id = ?", t, t, t, t, relationId);
            jdbc.update("UPDATE gr_entity" + widen + "id IN (SELECT source_entity_id FROM gr_relation WHERE id = ? "
                    + "UNION SELECT target_entity_id FROM gr_relation WHERE id = ?)", t, t, t, t, relationId, relationId);
        } else {
            jdbc.update("UPDATE gr_entity" + widen + "id = ?", t, t, t, t, entityId);
        }
    }

    // ================================================================ 提升为可信

    /**
     * {@code POST /graph/promote}：必须带审批单号。关系提升时，两端仍为候选的本组织实体一并提升；
     * 研判结论提升（verified）时，它依据的本组织候选对象一并提升。已是可信的对象跳过。
     */
    @Transactional
    public Map<String, Object> promote(Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        if (Guard.isPublic(ctx)) {
            throw new BasiraException(DataErrors.ORG_NOT_ALLOWED, Msg.of("data.graph.public_candidate"));
        }
        String approvalId = requireText(in, "approval_id", 40);
        String reason = requireText(in, "reason", 500);
        Batch b = new Batch(ctx, null, reason, approvalId, false);
        Set<String> entityIds = new LinkedHashSet<>();
        Set<String> relationIds = new LinkedHashSet<>();
        Set<String> assessmentIds = new LinkedHashSet<>();
        for (Map<String, Object> a : list(in, "assessments")) {
            String id = requireText(a, "id", 40);
            Map<String, Object> as = own(ctx, "assessment", id);
            checkVersion(a, as);
            assessmentIds.add(id);
            // include_basis=false：只采纳结论本身，依据由调用方逐个列出（决策 2 方案 C：审批人逐条勾选）
            if (Boolean.FALSE.equals(in.get("include_basis"))) {
                continue;
            }
            for (Object o : (List<?>) as.get("basis")) {
                Map<?, ?> ref = (Map<?, ?>) o;
                if ("relation".equals(ref.get("type"))) {
                    relationIds.add((String) ref.get("id"));
                } else if ("entity".equals(ref.get("type"))) {
                    entityIds.add((String) ref.get("id"));
                }
            }
        }
        Set<String> explicitRelations = new LinkedHashSet<>();
        for (Map<String, Object> r : list(in, "relations")) {
            String id = requireText(r, "id", 40);
            checkApprovedVersion("relation", r, own(ctx, "relation", id));
            explicitRelations.add(id);
        }
        relationIds.addAll(explicitRelations);
        Set<String> explicitEntities = new LinkedHashSet<>();
        for (Map<String, Object> e : list(in, "entities")) {
            String id = requireText(e, "id", 40);
            checkApprovedVersion("entity", e, own(ctx, "entity", id));
            explicitEntities.add(id);
        }
        entityIds.addAll(explicitEntities);
        if (relationIds.isEmpty() && entityIds.isEmpty() && assessmentIds.isEmpty()) {
            throw bad("nothing to promote");
        }
        List<Map<String, Object>> promoted = new ArrayList<>();
        for (String rid : relationIds) {
            Map<String, Object> r = rows.relation(rid, true);
            if (r == null || !ctx.orgId().equals(r.get("org_id"))) {
                continue; // 依据中的公共关系不提升（公共图谱没有可信层）
            }
            if (RELATION_INACTIVE.contains(r.get("state"))) {
                throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.inactive", rid));
            }
            entityIds.add((String) r.get("source_entity_id"));
            entityIds.add((String) r.get("target_entity_id"));
            if (!"TRUSTED".equals(r.get("tier"))) {
                jdbc.update("""
                        UPDATE gr_relation SET tier = 'TRUSTED', state = 'verified', promoted_by_approval = ?,
                          version = version + 1, updated_at = ? WHERE id = ?""", approvalId, Sql.ts(b.now), rid);
                Map<String, Object> after = rows.relation(rid, false);
                rows.version("relation", r, after, reason, approvalId);
                promoted.add(GraphRows.ref("relation", after));
            }
        }
        for (String eid : entityIds) {
            Map<String, Object> e = rows.entity(eid, true);
            if (e == null || !ctx.orgId().equals(e.get("org_id"))) {
                continue; // 关系一端是公共实体：保持公共候选
            }
            if (Set.of("merged", "denied").contains(e.get("state"))) {
                throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.inactive", eid));
            }
            if (!"TRUSTED".equals(e.get("tier"))) {
                jdbc.update("""
                        UPDATE gr_entity SET tier = 'TRUSTED', promoted_by_approval = ?, version = version + 1, updated_at = ?
                        WHERE id = ?""", approvalId, Sql.ts(b.now), eid);
                Map<String, Object> after = rows.entity(eid, false);
                rows.version("entity", e, after, reason, approvalId);
                promoted.add(GraphRows.ref("entity", after));
            }
        }
        for (String aid : assessmentIds) {
            Map<String, Object> a = rows.assessment(aid, true);
            if ("verified".equals(a.get("state"))) {
                continue;
            }
            // 只有分析员确认过的结论能被提升；待确认的结论不能借报告签发变成“已核实”（评审 Z32）
            if (!"analyst_confirmed".equals(a.get("state"))) {
                throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.inactive", aid));
            }
            // 依据重新记录为提升后的版本，避免自己的提升被当作“依据已变化”
            List<Map<String, Object>> basis = AssessmentService.snapshotBasis(rows, (List<?>) a.get("basis"));
            jdbc.update("""
                    UPDATE gr_assessment SET state = 'verified', approval_id = ?, basis = ?, version = version + 1, updated_at = ?
                    WHERE id = ?""", approvalId, Sql.jsonb(basis), Sql.ts(b.now), aid);
            Map<String, Object> after = rows.assessment(aid, false);
            rows.version("assessment", a, after, reason, approvalId);
            promoted.add(GraphRows.ref("assessment", after));
        }
        if (!promoted.isEmpty()) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("approval_id", approvalId);
            data.put("objects", promoted);
            events.publish(DataEvents.TOPIC, approvalId, "data.graph.promoted", data);
            rows.graphChanged(promoted, List.of(), reason);
            rows.basisChanged(promoted.stream().filter(p -> !"assessment".equals(p.get("object_type"))).toList(), assessmentIds);
        }
        return Map.of("approval_id", approvalId, "promoted", promoted);
    }

    /**
     * {@code POST /graph/demote}（评审 Z31）：把可信对象降回候选层。{@code type}（entity、relation、assessment）、{@code id}、
     * {@code expected_version}、{@code reason}（必填）、{@code approval_id}（经降级审批时）。
     * 实体、关系回到候选层（关系状态回到“分析员确认”）；结论从“已核实”回到“分析员确认”。以该对象为依据的结论标记“依据已动摇”。
     * 只降级指定的对象，不连带降级依据或相连的对象。只由业务服务调用（同提升权限）。
     */
    @Transactional
    public Map<String, Object> demote(Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        if (Guard.isPublic(ctx)) {
            throw new BasiraException(DataErrors.ORG_NOT_ALLOWED, Msg.of("data.graph.public_candidate"));
        }
        String type = requireText(in, "type", 16);
        String id = requireText(in, "id", 40);
        String reason = requireText(in, "reason", 500);
        String approvalId = text(in.get("approval_id"), 40);
        Batch b = new Batch(ctx, null, reason, approvalId, false);
        Map<String, Object> before = switch (type) {
            case "entity", "relation", "assessment" -> own(ctx, type, id);
            default -> throw bad("type");
        };
        checkApprovedVersion(type, in, before);
        switch (type) {
            case "entity" -> {
                if (!"TRUSTED".equals(before.get("tier"))) {
                    throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.not_trusted", id));
                }
                jdbc.update("""
                        UPDATE gr_entity SET tier = 'CANDIDATE', promoted_by_approval = NULL, version = version + 1, updated_at = ?
                        WHERE id = ?""", Sql.ts(b.now), id);
            }
            case "relation" -> {
                if (!"TRUSTED".equals(before.get("tier"))) {
                    throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.not_trusted", id));
                }
                jdbc.update("""
                        UPDATE gr_relation SET tier = 'CANDIDATE', promoted_by_approval = NULL,
                          state = CASE WHEN state = 'verified' THEN 'analyst_confirmed' ELSE state END,
                          version = version + 1, updated_at = ? WHERE id = ?""", Sql.ts(b.now), id);
            }
            default -> {
                if (!"verified".equals(before.get("state"))) {
                    throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.not_trusted", id));
                }
                jdbc.update("UPDATE gr_assessment SET state = 'analyst_confirmed', version = version + 1, updated_at = ? WHERE id = ?",
                        Sql.ts(b.now), id);
            }
        }
        Map<String, Object> after = rows.object(type, id, false);
        rows.version(type, before, after, reason, approvalId);
        Map<String, Object> ref = GraphRows.ref(type, after);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("approval_id", approvalId);
        data.put("reason", reason);
        data.put("objects", List.of(ref));
        events.publish(DataEvents.TOPIC, id, "data.graph.demoted", data);
        rows.graphChanged(List.of(ref), List.of(), reason);
        rows.basisChanged(List.of(ref), Set.of(id));
        return Map.of("demoted", ref);
    }

    // ================================================================ 合并

    /**
     * {@code POST /graph/entities/{id}/merge}：{@code merge_ids} 中的实体并入 {@code id}。关系和证据转到保留的实体，
     * 转移后首尾相同的关系标记为 revoked；被合并实体的名称并入别名。其他组织指向被合并公共实体的关联在读取时解析到保留的实体。
     */
    @Transactional
    public Map<String, Object> merge(String keepId, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        String reason = requireText(in, "reason", 500);
        String approvalId = text(in.get("approval_id"), 40);
        List<String> mergeIds = strings(in.get("merge_ids"));
        if (mergeIds.isEmpty() || mergeIds.size() > 50 || mergeIds.contains(keepId) || new LinkedHashSet<>(mergeIds).size() != mergeIds.size()) {
            throw bad("merge_ids");
        }
        Batch b = new Batch(ctx, ontology.current(), reason, approvalId, Guard.isPublic(ctx));
        Map<String, Object> keep = own(ctx, "entity", keepId);
        if (approvalId != null) {
            checkApprovedVersion("entity", in, keep); // 审批通过后执行：只是观测时间、别名等变化时不算冲突（评审 Z26）
        } else {
            checkVersion(in, keep);
        }
        List<Map<String, Object>> merged = new ArrayList<>();
        for (String id : mergeIds) {
            Map<String, Object> m = own(ctx, "entity", id);
            merged.add(m);
        }
        for (Map<String, Object> e : concat(keep, merged)) {
            if ("merged".equals(e.get("state"))) {
                throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.merged", e.get("id")));
            }
            requireApprovalIfTrusted(b, e);
        }
        String keepType = (String) keep.get("type");
        for (Map<String, Object> m : merged) {
            String t = (String) m.get("type");
            if (!b.onto.isA(keepType, t) && !b.onto.isA(t, keepType)) {
                throw new BasiraException(DataErrors.ONTOLOGY_VIOLATION, Msg.of("data.graph.merge_type", t, keepType));
            }
        }
        // 保留实体：别名、识别码（保留实体的值优先）、首末时间
        List<String> aliases = new ArrayList<>(strings(keep.get("aliases")));
        Map<String, String> identifiers = new LinkedHashMap<>(stringMap(keep.get("identifiers")));
        Instant first = time(keep.get("first_seen"));
        Instant last = time(keep.get("last_seen"));
        Map<String, List<String>> aliasesAdded = new LinkedHashMap<>();
        Map<String, Map<String, String>> idsAdded = new LinkedHashMap<>();
        for (Map<String, Object> m : merged) {
            List<String> addedA = new ArrayList<>();
            Map<String, String> addedI = new LinkedHashMap<>();
            for (String a : concat((String) m.get("label"), strings(m.get("aliases")))) {
                if (!a.equals(keep.get("label")) && !aliases.contains(a)) {
                    aliases.add(a);
                    addedA.add(a);
                }
            }
            stringMap(m.get("identifiers")).forEach((k, v) -> {
                if (identifiers.putIfAbsent(k, v) == null) {
                    addedI.put(k, v);
                }
            });
            aliasesAdded.put((String) m.get("id"), addedA);
            idsAdded.put((String) m.get("id"), addedI);
            first = min(first, time(m.get("first_seen")));
            last = max(last, time(m.get("last_seen")));
        }
        b.onto.checkIdentifiers(keepType, identifiers);
        List<String> keys = new ArrayList<>(MatchKeys.keys((String) keep.get("label"), aliases, identifiers));
        // 属性值（评审 R5-P04）：被合并实体的值连同来源复制到保留实体，冲突保留、可见；显示值重新计算
        Map<String, String> logIds = new LinkedHashMap<>();
        for (Map<String, Object> m : merged) {
            String logId = Ids.next("MRG");
            logIds.put((String) m.get("id"), logId);
            props.copyForMerge(keepId, (String) m.get("id"), logId);
        }
        jdbc.update("""
                UPDATE gr_entity SET aliases = ?, identifiers = ?, match_keys = ?, first_seen = ?, last_seen = ?, properties = ?,
                  curated = curated OR ?, version = version + 1, updated_at = ? WHERE id = ?""",
                Sql.array(aliases), Sql.jsonb(identifiers), Sql.array(keys), Sql.ts(first), Sql.ts(last), Sql.jsonb(props.project(keepId)),
                b.curated, Sql.ts(b.now), keepId);
        Map<String, Object> keepAfter = rows.entity(keepId, false);
        rows.version("entity", keep, keepAfter, reason, approvalId);
        b.changed.add(GraphRows.ref("entity", keepAfter));

        for (Map<String, Object> m : merged) {
            String mid = (String) m.get("id");
            jdbc.update("""
                    UPDATE gr_entity SET state = 'merged', merged_into = ?, curated = curated OR ?, version = version + 1,
                      updated_at = ? WHERE id = ?""", keepId, b.curated, Sql.ts(b.now), mid);
            Map<String, Object> after = rows.entity(mid, false);
            rows.version("entity", m, after, reason, approvalId);
            b.changed.add(GraphRows.ref("entity", after));
            List<Map<String, Object>> moved = new ArrayList<>();
            // 本组织的关系转到保留实体
            List<String> rels = jdbc.query("""
                    SELECT id FROM gr_relation WHERE org_id = ? AND (source_entity_id = ? OR target_entity_id = ?) FOR UPDATE""",
                    (rs, i) -> rs.getString(1), ctx.orgId(), mid, mid);
            for (String rid : rels) {
                Map<String, Object> r = rows.relation(rid, false);
                String s = mid.equals(r.get("source_entity_id")) ? keepId : (String) r.get("source_entity_id");
                String t = mid.equals(r.get("target_entity_id")) ? keepId : (String) r.get("target_entity_id");
                boolean selfLoop = s.equals(t);
                Map<String, Object> mv = new LinkedHashMap<>();
                mv.put("id", rid);
                mv.put("source", r.get("source_entity_id"));
                mv.put("target", r.get("target_entity_id"));
                mv.put("state", r.get("state"));
                moved.add(mv);
                jdbc.update("""
                        UPDATE gr_relation SET source_entity_id = ?, target_entity_id = ?,
                          state = CASE WHEN ? THEN 'revoked' ELSE state END, version = version + 1, updated_at = ? WHERE id = ?""",
                        s, t, selfLoop, Sql.ts(b.now), rid);
                Map<String, Object> ra = rows.relation(rid, false);
                rows.version("relation", r, ra, reason, approvalId);
                b.changed.add(GraphRows.ref("relation", ra));
            }
            List<String> evidence = jdbc.query("UPDATE gr_evidence SET entity_id = ? WHERE org_id = ? AND entity_id = ? RETURNING id",
                    (rs, i) -> rs.getString(1), keepId, ctx.orgId(), mid);
            jdbc.update("""
                    INSERT INTO gr_merge_log (id, org_id, keep_id, merged_id, merged_state, aliases_added, identifiers_added, relations,
                      evidence_ids, reason, merged_by, merged_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    logIds.get(mid), ctx.orgId(), keepId, mid, m.get("state"), Sql.array(aliasesAdded.get(mid)),
                    Sql.jsonb(idsAdded.get(mid)), Sql.jsonb(moved), Sql.array(evidence), reason, ctx.actorId(), Sql.ts(b.now));
        }
        rows.graphChanged(b.changed, List.of(), reason);
        rows.basisChanged(b.changed, Set.of());
        return Map.of("id", keepId, "version", keepAfter.get("version"), "merged_ids", mergeIds, "changed", b.changed);
    }

    // ================================================================ 拆分

    /** {@code GET /graph/entities/{id}/merges}：并入该实体、尚未拆分的实体。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> merges(String keepId) {
        Guard.dataOrg();
        return jdbc.queryForList("""
                SELECT l.id, l.merged_id, e.label AS merged_label, e.type AS merged_type, e.tier AS merged_tier, l.reason, l.merged_by,
                  l.merged_at, l.aliases_added, l.identifiers_added::text AS identifiers_added,
                  cardinality(l.evidence_ids) AS evidence_count, jsonb_array_length(l.relations) AS relation_count,
                  (SELECT count(*) FROM gr_evidence v WHERE v.org_id = l.org_id AND v.entity_id = l.keep_id AND v.created_at > l.merged_at)
                    AS evidence_after,
                  (SELECT count(*) FROM gr_relation r WHERE r.org_id = l.org_id AND (r.source_entity_id = l.keep_id OR r.target_entity_id = l.keep_id)
                    AND r.created_at > l.merged_at) AS relations_after
                FROM gr_merge_log l JOIN gr_entity e ON e.id = l.merged_id
                WHERE l.keep_id = ? AND l.split_at IS NULL ORDER BY l.merged_at DESC LIMIT 100""", keepId).stream()
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>(r);
                    m.put("merged_at", ((java.sql.Timestamp) r.get("merged_at")).toInstant().toString());
                    m.put("aliases_added", sqlArray(r.get("aliases_added")));
                    m.put("identifiers_added", Sql.parse((String) r.get("identifiers_added")));
                    return m;
                }).toList();
    }

    /**
     * {@code POST /graph/entities/{id}/split}：拆分错误合并，{@code merged_id} 从 {@code id} 中拆出（按合并记录恢复）。
     * <ul>
     *   <li>被合并实体恢复原来的状态；合并时并入的别名、识别码从保留实体移除（之后被修改过的识别码保留）。</li>
     *   <li>合并时转移的关系：仍连在保留实体上的恢复原来的两端；因合并成为自环而撤销的恢复原来的状态。</li>
     *   <li>合并时转移的证据：仍指向保留实体的转回。合并之后新增的关系、证据留在保留实体，需要人工处理。</li>
     *   <li>可信层的实体需要审批（与合并相同）。其他组织指向被合并公共实体的关联在读取时不再解析到保留实体。</li>
     * </ul>
     */
    @Transactional
    public Map<String, Object> split(String keepId, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        String reason = requireText(in, "reason", 500);
        String approvalId = text(in.get("approval_id"), 40);
        String mergedId = requireText(in, "merged_id", 40);
        Batch b = new Batch(ctx, ontology.current(), reason, approvalId, Guard.isPublic(ctx));
        Map<String, Object> keep = own(ctx, "entity", keepId);
        if (approvalId != null) {
            checkApprovedVersion("entity", in, keep);
        } else {
            checkVersion(in, keep);
        }
        if ("merged".equals(keep.get("state"))) {
            throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.merged", keepId));
        }
        Map<String, Object> merged = own(ctx, "entity", mergedId);
        List<Map<String, Object>> logs = jdbc.queryForList("""
                SELECT id, merged_state, merged_at, aliases_added, identifiers_added::text AS identifiers_added, relations::text AS relations,
                  evidence_ids FROM gr_merge_log WHERE keep_id = ? AND merged_id = ? AND split_at IS NULL
                ORDER BY merged_at DESC LIMIT 1 FOR UPDATE""", keepId, mergedId);
        if (logs.isEmpty() || !"merged".equals(merged.get("state")) || !keepId.equals(merged.get("merged_into"))) {
            throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.not_merged", mergedId, keepId));
        }
        requireApprovalIfTrusted(b, keep);
        Map<String, Object> log = logs.get(0);
        List<String> aliasesAdded = sqlArray(log.get("aliases_added"));
        Map<String, String> idsAdded = stringMap(Sql.parse((String) log.get("identifiers_added")));
        // 保留实体：移除合并时并入的别名和识别码
        List<String> aliases = new ArrayList<>(strings(keep.get("aliases")));
        aliases.removeAll(aliasesAdded);
        Map<String, String> identifiers = new LinkedHashMap<>(stringMap(keep.get("identifiers")));
        idsAdded.forEach((k, v) -> identifiers.remove(k, v));
        List<String> keys = new ArrayList<>(MatchKeys.keys((String) keep.get("label"), aliases, identifiers));
        // 合并时复制来的属性值删除（原值仍在被合并实体上），显示值重新计算
        props.removeMergeCopies(keepId, (String) log.get("id"));
        jdbc.update("""
                UPDATE gr_entity SET aliases = ?, identifiers = ?, match_keys = ?, properties = ?, curated = curated OR ?, version = version + 1,
                  updated_at = ? WHERE id = ?""", Sql.array(aliases), Sql.jsonb(identifiers), Sql.array(keys), Sql.jsonb(props.project(keepId)),
                b.curated, Sql.ts(b.now), keepId);
        Map<String, Object> keepAfter = rows.entity(keepId, false);
        rows.version("entity", keep, keepAfter, reason, approvalId);
        b.changed.add(GraphRows.ref("entity", keepAfter));
        // 被合并实体恢复
        jdbc.update("""
                UPDATE gr_entity SET state = ?, merged_into = NULL, curated = curated OR ?, version = version + 1, updated_at = ?
                WHERE id = ?""", log.get("merged_state"), b.curated, Sql.ts(b.now), mergedId);
        Map<String, Object> mergedAfter = rows.entity(mergedId, false);
        rows.version("entity", merged, mergedAfter, reason, approvalId);
        b.changed.add(GraphRows.ref("entity", mergedAfter));
        // 关系
        int relationsRestored = 0;
        for (Object o : (List<?>) Sql.parse((String) log.get("relations"))) {
            Map<?, ?> mv = (Map<?, ?>) o;
            String rid = (String) mv.get("id");
            Map<String, Object> r = rows.object("relation", rid, true);
            if (r == null) {
                continue;
            }
            String src = (String) mv.get("source");
            String tgt = (String) mv.get("target");
            boolean srcOk = src.equals(r.get("source_entity_id")) || (mergedId.equals(src) && keepId.equals(r.get("source_entity_id")));
            boolean tgtOk = tgt.equals(r.get("target_entity_id")) || (mergedId.equals(tgt) && keepId.equals(r.get("target_entity_id")));
            if (!srcOk || !tgtOk) {
                continue; // 合并之后又被修改过：不动
            }
            boolean wasLoop = keepId.equals(r.get("source_entity_id")) && keepId.equals(r.get("target_entity_id"));
            String state = wasLoop && "revoked".equals(r.get("state")) ? (String) mv.get("state") : (String) r.get("state");
            if (src.equals(r.get("source_entity_id")) && tgt.equals(r.get("target_entity_id")) && state.equals(r.get("state"))) {
                continue;
            }
            jdbc.update("""
                    UPDATE gr_relation SET source_entity_id = ?, target_entity_id = ?, state = ?, version = version + 1, updated_at = ?
                    WHERE id = ?""", src, tgt, state, Sql.ts(b.now), rid);
            Map<String, Object> ra = rows.relation(rid, false);
            rows.version("relation", r, ra, reason, approvalId);
            b.changed.add(GraphRows.ref("relation", ra));
            relationsRestored++;
        }
        int evidence = jdbc.update("UPDATE gr_evidence SET entity_id = ? WHERE id = ANY (?) AND entity_id = ?", mergedId,
                Sql.array(sqlArray(log.get("evidence_ids"))), keepId);
        jdbc.update("UPDATE gr_merge_log SET split_at = ?, split_by = ? WHERE id = ?", Sql.ts(b.now), ctx.actorId(), log.get("id"));
        // 合并之后新增到保留实体上的证据和关系不能自动判断归属，列出来交给拆分人处理（评审 Z11）
        Object mergedAt = log.get("merged_at");
        List<Map<String, Object>> leftEvidence = jdbc.queryForList("""
                SELECT id, asset_id, snippet FROM gr_evidence WHERE org_id = ? AND entity_id = ? AND created_at > ? ORDER BY created_at LIMIT 200""",
                ctx.orgId(), keepId, mergedAt);
        List<Map<String, Object>> leftRelations = jdbc.queryForList("""
                SELECT id, type, source_entity_id, target_entity_id FROM gr_relation
                WHERE org_id = ? AND (source_entity_id = ? OR target_entity_id = ?) AND created_at > ? ORDER BY created_at LIMIT 200""",
                ctx.orgId(), keepId, keepId, mergedAt);
        rows.graphChanged(b.changed, List.of(), reason);
        rows.basisChanged(b.changed, Set.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", keepId);
        out.put("version", keepAfter.get("version"));
        out.put("split_id", mergedId);
        out.put("relations_restored", relationsRestored);
        out.put("evidence_restored", evidence);
        out.put("left_behind", Map.of("evidence", leftEvidence, "relations", leftRelations));
        out.put("changed", b.changed);
        return out;
    }

    private static List<String> sqlArray(Object v) {
        try {
            if (v instanceof java.sql.Array a) {
                return List.of((String[]) a.getArray());
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        return v instanceof String[] s ? List.of(s) : List.of();
    }

    // ================================================================ 工具

    /** 本组织的对象（PUBLIC 对象对业务组织只读）。 */
    private Map<String, Object> own(BasiraContext ctx, String type, String id) {
        // 先不加锁读取：SELECT … FOR UPDATE 还受 UPDATE 策略约束，公共对象对业务组织会“看不见”，无法给出准确的提示
        Map<String, Object> o = rows.object(type, id, false);
        if (o == null) {
            throw GraphRows.notFound();
        }
        if (!ctx.orgId().equals(o.get("org_id"))) {
            throw new BasiraException(DataErrors.ORG_NOT_ALLOWED, Msg.of("data.graph.read_only", id));
        }
        return rows.object(type, id, true);
    }

    private Map<String, Object> endpoint(String id) {
        Map<String, Object> e = rows.entity(id, false);
        if (e == null) {
            throw GraphRows.notFound();
        }
        if ("merged".equals(e.get("state"))) {
            throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.graph.merged", id));
        }
        return e;
    }

    /**
     * 审批通过后执行（提升、合并、拆分）时不因印证、证据、观测时间的变化而失败（评审 Z26）：审批期间印证强度写回、新证据带来的观测时间和机器置信度变化
     * 都会让版本号增加，但审批人批准的内容（类型、两端、描述、有效期、状态、名称、识别码……）没有变。
     * 期望版本之后的每个版本都只改了这些字段时照常提升；改了其他字段时仍是版本冲突，并在详情中列出改了哪些字段。
     */
    static final Set<String> NON_SEMANTIC_RELATION = Set.of("corroboration_strength", "machine_confidence", "first_seen", "last_seen",
            "admiralty_reliability", "admiralty_credibility", "ontology_version");
    static final Set<String> NON_SEMANTIC_ENTITY = Set.of("machine_confidence", "first_seen", "last_seen", "ontology_version", "aliases",
            "properties");

    private void checkApprovedVersion(String type, Map<String, Object> in, Map<String, Object> current) {
        Integer expected = intOrNull(in.get("expected_version"));
        if (expected == null) {
            throw bad("expected_version");
        }
        int now = ((Number) current.get("version")).intValue();
        if (expected == now) {
            return;
        }
        Set<String> changed = new java.util.TreeSet<>();
        int versions = 0;
        if (expected < now) {
            Object[] range = {type, current.get("id"), expected, now};
            versions = jdbc.queryForObject("SELECT count(*) FROM da_object_version WHERE object_type = ? AND object_id = ? AND version > ? AND version <= ?",
                    Integer.class, range);
            changed.addAll(jdbc.queryForList("""
                    SELECT DISTINCT jsonb_object_keys(diff) FROM da_object_version
                    WHERE object_type = ? AND object_id = ? AND version > ? AND version <= ?""", String.class, range));
        }
        Set<String> allowed = "relation".equals(type) ? NON_SEMANTIC_RELATION : NON_SEMANTIC_ENTITY;
        if (expected < now && versions == now - expected && allowed.containsAll(changed)) {
            return;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("id", current.get("id"));
        detail.put("expected_version", expected);
        detail.put("current_version", now);
        detail.put("changed_fields", List.copyOf(changed));
        throw new BasiraException(DataErrors.VERSION_CONFLICT,
                Msg.of("data.graph.changed_since", current.get("id"), String.join(", ", changed.isEmpty() ? Set.of("version") : changed)), detail);
    }

    private static void checkVersion(Map<String, Object> in, Map<String, Object> current) {
        Integer expected = intOrNull(in.get("expected_version"));
        if (expected == null) {
            throw bad("expected_version");
        }
        if (!Objects.equals(expected, current.get("version"))) {
            throw new BasiraException(DataErrors.VERSION_CONFLICT, Map.of("id", current.get("id"),
                    "expected_version", expected, "current_version", current.get("version")));
        }
    }

    /**
     * 强识别码在组织内唯一（评审 Z10）：同一组织中不能有两个（未合并的）实体持有同一个识别码，
     * 否则消歧时“识别码命中”不再可靠。只检查本次新增的识别码；同一识别码的并发写入按键加事务锁串行。
     */
    private void requireUniqueIdentifiers(Batch b, String selfId, Map<String, Object> before, List<String> keys) {
        Set<String> had = before == null ? Set.of() : new java.util.HashSet<>(strings(before.get("match_keys")));
        List<String> added = keys.stream().filter(k -> k.startsWith("id:") && !had.contains(k)).sorted().toList();
        for (String k : added) {
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(? || '|' || ?, 0))", b.ctx.orgId(), k);
        }
        if (added.isEmpty()) {
            return;
        }
        List<String> taken = jdbc.queryForList("""
                SELECT id FROM gr_entity WHERE org_id = ? AND state NOT IN ('merged', 'denied') AND id <> coalesce(?, '') AND match_keys && ?::text[]
                ORDER BY id LIMIT 1""", String.class, b.ctx.orgId(), selfId, Sql.array(added));
        if (!taken.isEmpty()) {
            throw new BasiraException(DataErrors.IDENTIFIER_TAKEN,
                    Msg.of("data.graph.identifier_taken", String.join(", ", added), taken.get(0)));
        }
    }

    private static void requireApprovalIfTrusted(Batch b, Map<String, Object> obj) {
        if ("TRUSTED".equals(obj.get("tier")) && (b.approvalId == null || !b.ctx.hasPermission(PROMOTE))) {
            throw new BasiraException(b.approvalId == null ? DataErrors.OBJECT_STATE : SdkErrors.PERMISSION_DENIED,
                    Msg.of("data.graph.trusted_needs_approval", obj.get("id")));
        }
    }

    private String entityRef(Batch b, Object v) {
        return objectRef(b.entityRefs, v);
    }

    /** {"id": "…"} 或 {"ref": "…"}（同一批中新建的对象）。 */
    private static String objectRef(Map<String, String> refs, Object v) {
        if (!(v instanceof Map<?, ?> m)) {
            throw bad("reference");
        }
        if (m.get("id") != null) {
            return m.get("id").toString();
        }
        String id = m.get("ref") == null ? null : refs.get(m.get("ref").toString());
        if (id == null) {
            throw bad("ref " + m.get("ref"));
        }
        return id;
    }

    private int count(String sql, Object... args) {
        Integer n = jdbc.queryForObject(sql, Integer.class, args);
        return n == null ? 0 : n;
    }

    private static String table(String type) {
        return switch (type) {
            case "entity" -> "gr_entity";
            case "relation" -> "gr_relation";
            default -> "gr_assessment";
        };
    }

    private static Object pick(Map<String, Object> in, Map<String, Object> before, String key) {
        if (in.containsKey(key)) {
            return in.get(key);
        }
        return before == null ? null : before.get(key);
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> list(Map<String, Object> in, String key) {
        Object v = in.get(key);
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> l) || l.stream().anyMatch(x -> !(x instanceof Map))) {
            throw bad(key);
        }
        return (List<Map<String, Object>>) v;
    }

    static List<String> strings(Object v) {
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> l)) {
            throw bad("list");
        }
        List<String> out = new ArrayList<>();
        for (Object x : l) {
            if (x == null || x.toString().isBlank() || x.toString().length() > 500) {
                throw bad("list item");
            }
            out.add(x.toString());
        }
        return out;
    }

    private static Map<String, String> stringMap(Object v) {
        if (v == null) {
            return Map.of();
        }
        if (!(v instanceof Map<?, ?> m)) {
            throw bad("identifiers");
        }
        Map<String, String> out = new LinkedHashMap<>();
        m.forEach((k, x) -> {
            if (x == null) {
                throw bad("identifiers");
            }
            out.put(k.toString(), x.toString());
        });
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> objectMap(Object v) {
        if (v == null) {
            return Map.of();
        }
        if (!(v instanceof Map<?, ?>)) {
            throw bad("properties");
        }
        return new LinkedHashMap<>((Map<String, Object>) v);
    }

    static String requireText(Map<String, ?> in, String key, int max) {
        String s = text(in.get(key), max);
        if (s == null) {
            throw bad(key);
        }
        return s;
    }

    static String text(Object v, int max) {
        if (v == null || v.toString().isBlank()) {
            return null;
        }
        String s = v.toString();
        if (s.length() > max) {
            throw bad("too long");
        }
        return s;
    }

    static Integer intOrNull(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        throw bad(String.valueOf(v));
    }

    private static Double num(Object v) {
        return v instanceof Number n ? n.doubleValue() : null;
    }

    private static Float confidence(Object v) {
        if (v == null) {
            return null;
        }
        if (!(v instanceof Number n) || n.doubleValue() < 0 || n.doubleValue() > 1) {
            throw bad("machine_confidence");
        }
        return n.floatValue();
    }

    static Instant time(Object v) {
        if (v == null) {
            return null;
        }
        if (v instanceof Instant i) {
            return i;
        }
        try {
            return Instant.parse(v.toString());
        } catch (DateTimeParseException e) {
            throw bad("time " + v);
        }
    }

    private static Instant min(Instant a, Instant b) {
        return a == null ? b : b == null ? a : a.isBefore(b) ? a : b;
    }

    private static Instant max(Instant a, Instant b) {
        return a == null ? b : b == null ? a : a.isAfter(b) ? a : b;
    }

    @SafeVarargs
    private static <T> List<T> concat(T first, List<T>... rest) {
        List<T> out = new ArrayList<>();
        out.add(first);
        for (List<T> r : rest) {
            out.addAll(r);
        }
        return out;
    }

    static BasiraException bad(String field) {
        return new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", field));
    }
}
