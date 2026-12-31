package com.basira.biz.fusion;

import com.basira.biz.client.DataClient;
import com.basira.biz.config.BizProperties;
import com.basira.biz.corroboration.Corroborator;
import com.basira.biz.ontology.Ontology;
import com.basira.biz.ontology.OntologyService;
import com.basira.biz.outbound.Outbound;
import com.basira.biz.rule.RuleRunner;
import com.basira.biz.support.OrgScope;
import com.basira.biz.support.Sql;
import com.basira.biz.watch.WatchIndex;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.core.text.MatchKeys;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 融合编排（第 2 章）。一条素材的预处理结果入库后，在素材所属的图谱中（组织素材 → 本组织图谱；公共素材 → 公共图谱）：
 * <ol>
 *   <li>实体消歧（2.4）：识别码一致 → 关联；名称一致且只有一个候选 → 关联（身份依据记为名称）；多个候选或类型不一致 →
 *       新建并生成合并建议；没有候选 → 新建。组织图谱新建实体时，与公共实体识别码一致的自动关联，名称一致的生成关联建议。</li>
 *   <li>断言转换为候选关系：同样两端、同类型的关系已存在时追加证据，否则新建。</li>
 *   <li>第 1、2 步一次写入数据/知识服务（幂等键为“组织 + 素材 + 预处理任务”）。</li>
 *   <li>对新增或新增了证据的关系做交叉印证，印证强度写回数据服务。</li>
 *   <li>执行内容规则和印证规则。公共素材：按关注范围找出要提醒的组织，在各组织中执行它们的规则，告警归该组织。</li>
 * </ol>
 * 同一组织、素材、预处理任务只融合一次（{@code biz_fusion}）；失败后重新投递时从头执行，写入和告警都是幂等的。
 */
public class FusionService {

    private static final Logger log = LoggerFactory.getLogger(FusionService.class);
    /** 融合写入图谱时的原因前缀。融合已对本批关系做过印证，带这个原因的 {@code data.graph.changed} 不再重复印证。 */
    public static final String REASON_PREFIX = "融合素材 ";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DataClient data;
    private final OntologyService ontology;
    private final Corroborator corroborator;
    private final RuleRunner rules;
    private com.basira.biz.rule.RiskScorer riskScorer;

    /** 风险分：公共素材在没有关注它的组织中也打分。 */
    public void setRiskScorer(com.basira.biz.rule.RiskScorer riskScorer) {
        this.riskScorer = riskScorer;
    }
    private final WatchIndex watch;
    private final Outbound outbound;
    private final OrgScope orgScope;
    private final BizProperties props;
    private final Clock clock;
    private final com.basira.biz.support.OrgStatus orgStatus;

    public FusionService(JdbcTemplate jdbc, TransactionTemplate tx, DataClient data, OntologyService ontology,
                         Corroborator corroborator, RuleRunner rules, WatchIndex watch, Outbound outbound, OrgScope orgScope,
                         BizProperties props, Clock clock,
                         com.basira.biz.support.OrgStatus orgStatus) {
        this.orgStatus = orgStatus;
        this.jdbc = jdbc;
        this.tx = tx;
        this.data = data;
        this.ontology = ontology;
        this.corroborator = corroborator;
        this.rules = rules;
        this.watch = watch;
        this.outbound = outbound;
        this.orgScope = orgScope;
        this.props = props;
        this.clock = clock;
    }

    /** 一个提及的消歧结果。 */
    private static final class Resolution {
        String entityId;     // 已有实体
        String ref;          // 本批新建的实体
        String basis;        // identifier / name / doubt
        String type;         // 实体类型：已有实体取其存储的类型，新建的取提及的类型
        String firstSegment; // 本素材中第一次提及所在的分段
        Map<String, String> segments = new LinkedHashMap<>(); // 分段 → 该分段中的提及文本
        List<String> mergeCandidates = List.of();
        List<String> publicNameMatches = List.of();
        /** 识别码冲突（评审 Z10）：候选实体 → 冲突的识别码（类型 → [提及中的值, 实体的值]）。 */
        Map<String, Map<String, List<String>>> conflicts = new LinkedHashMap<>();
        Set<String> keys = new LinkedHashSet<>();
        /** 否决记忆（评审 Z49）：提及对应分析员已否决的实体，本次不新建、不关联、不产生关系。 */
        String deniedEntityId;
        /** 原文明说的别名（doc/实体手工合并设计.md 第 9 节），写入实体的别名。 */
        Set<String> aliases = new LinkedHashSet<>();
        /** 本批新建的实体（别名在写入前补上）。 */
        Map<String, Object> newEntity;
        /** 别名命中本组织的其他实体：生成合并建议，不自动合并。 */
        Set<String> aliasCandidates = new LinkedHashSet<>();
        /** 别名所在的分段和别名，用于合并建议的原文片段。 */
        String aliasSegment;
        String aliasText;

        Map<String, Object> target() {
            return entityId != null ? Map.of("id", entityId) : Map.of("ref", ref);
        }
    }

    /** 融合一条素材。调用方须在素材所属组织的上下文中执行。@return 是否执行了融合（已融合过时为 false） */
    public boolean fuse(String assetId, String taskId) {
        String org = ContextHolder.require().orgId();
        if (orgStatus.isDisabled(org)) {
            return false; // 组织已停用：不再融合（素材仍在数据/知识服务中）
        }
        Instant now = clock.instant();
        String fusionId = tx.execute(s -> {
            jdbc.update("""
                    INSERT INTO biz_fusion (id, org_id, asset_id, task_id, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'RUNNING', ?, ?) ON CONFLICT (org_id, asset_id, task_id) DO NOTHING""",
                    Ids.next("FUS"), org, assetId, taskId, Sql.ts(now), Sql.ts(now));
            Map<String, Object> f = jdbc.queryForMap("SELECT id, status FROM biz_fusion WHERE asset_id = ? AND task_id = ? FOR UPDATE",
                    assetId, taskId);
            if ("SUCCEEDED".equals(f.get("status"))) {
                return null;
            }
            jdbc.update("UPDATE biz_fusion SET status = 'RUNNING', attempts = attempts + 1, updated_at = ? WHERE id = ?",
                    Sql.ts(now), f.get("id"));
            return (String) f.get("id");
        });
        if (fusionId == null) {
            return false;
        }
        try {
            Map<String, Object> stats = run(org, assetId, taskId);
            tx.executeWithoutResult(s -> jdbc.update("UPDATE biz_fusion SET status = 'SUCCEEDED', stats = ?, error = NULL, updated_at = ? WHERE id = ?",
                    Sql.jsonb(stats), Sql.ts(clock.instant()), fusionId));
            return true;
        } catch (RuntimeException e) {
            String err = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            tx.executeWithoutResult(s -> jdbc.update("UPDATE biz_fusion SET status = 'FAILED', error = ?, updated_at = ? WHERE id = ?",
                    err.length() > 500 ? err.substring(0, 500) : err, Sql.ts(clock.instant()), fusionId));
            throw e;
        }
    }

    private Map<String, Object> run(String org, String assetId, String taskId) {
        Ontology onto = ontology.current();
        Map<String, Object> asset = data.asset(assetId);
        String family = props.sourceFamily((String) asset.get("source_type"));
        List<Map<String, Object>> mentions = data.mentions(assetId);
        List<Map<String, Object>> assertions = data.assertions(assetId);
        List<Map<String, Object>> segments = data.segments(assetId);

        // 1. 消歧
        Map<String, Resolution> byMention = new HashMap<>();
        Map<String, Resolution> byAnchor = new HashMap<>();
        List<Map<String, Object>> newEntities = new ArrayList<>();
        // 关联到已有实体时，提及带来的、实体还没有的强识别码写回实体（评审 Z10：否则下一次同名不同识别码的提及无法识别冲突）
        Map<String, Map<String, Object>> idTargets = new LinkedHashMap<>();
        Map<String, Map<String, String>> idAdditions = new LinkedHashMap<>();
        Map<String, Resolution> refs = new LinkedHashMap<>();
        // 提及上的属性（模型抽取）按来源写为属性值（评审 R5-P04）：来源为本素材、本提及，可靠度取素材的信源评级
        List<Map<String, Object>> propertyValues = new ArrayList<>();
        String reliability = asset.get("metadata") instanceof Map<?, ?> md && md.get("source_reliability") instanceof String rl
                && rl.matches("[A-F]") ? rl : null;
        int linked = 0;
        int suppressed = 0;
        Map<Map<String, Object>, Map<String, Object>> shortForms = shortForms(onto, mentions);
        // 带别名的提及先处理：后文单独出现的别名提及按别名归到同一实体
        List<Map<String, Object>> ordered = new ArrayList<>(mentions);
        ordered.sort(java.util.Comparator.comparing(x -> aliasesOf(x).isEmpty()));
        for (Map<String, Object> m : ordered) {
            String type = onto.normalizeType((String) m.get("entity_type"));
            String text = (String) m.get("text");
            if (type == null || text == null || text.isBlank()) {
                continue;
            }
            String surface = text;
            Map<String, Object> full = shortForms.get(m);
            if (full != null) {
                // 同一素材里的简称（“Williams”）按全称（“USS Hershel Williams”）消歧、建实体；简称不作为实体的匹配键
                type = onto.normalizeType((String) full.get("entity_type"));
                text = (String) full.get("text");
            }
            Map<String, String> ids = strongIds(onto, type, m.get("identifiers"));
            List<String> idKeys = new ArrayList<>();
            ids.forEach((k, v) -> {
                String key = MatchKeys.identifierKey(k, v);
                if (key != null) {
                    idKeys.add(key);
                }
            });
            String nameKey = MatchKeys.nameKey(text);
            // 同一素材内：有识别码的提及按任一识别码归为同一对象（不分类型，识别码在组织内唯一），否则按类型 + 名称
            String anchor = idKeys.isEmpty() ? type + "|" + nameKey : idKeys.get(0);
            Resolution r = idKeys.stream().map(byAnchor::get).filter(x -> x != null).findFirst().orElse(byAnchor.get(anchor));
            List<String> aliasKeys = new ArrayList<>();
            for (String a : aliasesOf(m)) {
                String k = MatchKeys.nameKey(a);
                if (k != null && !k.equals(nameKey) && !aliasKeys.contains(k)) {
                    aliasKeys.add(k);
                }
            }
            if (r == null) {
                r = resolve(org, onto, type, ids, idKeys, nameKey, idTargets, idAdditions);
                if (r.type == null) {
                    r.type = type;
                }
                // 名称没有命中、别名只命中本组织一个实体：关联到它（与名称匹配自动关联同理），本名加为它的别名
                if (r.entityId == null && r.deniedEntityId == null && r.mergeCandidates.isEmpty() && r.conflicts.isEmpty()
                        && !aliasKeys.isEmpty()) {
                    List<Map<String, Object>> hits = aliasHits(org, onto, type, ids, aliasKeys, null);
                    if (hits.size() == 1) {
                        r.entityId = (String) hits.get(0).get("id");
                        r.type = (String) hits.get(0).get("type");
                        r.basis = "name";
                        r.aliases.add(text.strip());
                        r.publicNameMatches = List.of();
                    }
                }
                if (r.deniedEntityId != null) {
                    suppressed++;
                } else if (r.entityId == null) {
                    r.ref = "e" + (newEntities.size() + 1);
                    Map<String, Object> e = new LinkedHashMap<>();
                    e.put("ref", r.ref);
                    e.put("type", type);
                    e.put("label", text.strip());
                    e.put("identifiers", ids);
                    e.put("origin", "EXTRACTED");
                    if (r.publicNameMatches.size() == 1 && r.publicNameMatches.get(0).startsWith("id:")) {
                        e.put("public_entity_id", r.publicNameMatches.get(0).substring(3));
                        r.publicNameMatches = List.of();
                    }
                    newEntities.add(e);
                    r.newEntity = e;
                    refs.put(r.ref, r);
                } else {
                    linked++;
                }
                if (nameKey != null) {
                    r.keys.add(nameKey);
                }
                r.keys.addAll(idKeys);
                byAnchor.put(anchor, r);
            }
            for (String k : idKeys) {
                byAnchor.putIfAbsent(k, r);
            }
            if (r.deniedEntityId != null) {
                continue;
            }
            // 别名：作为本素材内的对应键，写入实体；命中本组织其他实体的，记为合并建议的候选
            if (!aliasKeys.isEmpty()) {
                for (String a : aliasesOf(m)) {
                    String k = MatchKeys.nameKey(a);
                    if (k != null && !k.equals(nameKey)) {
                        r.aliases.add(a);
                        byAnchor.putIfAbsent(r.type + "|" + k, r);
                        byAnchor.putIfAbsent(type + "|" + k, r);
                        r.keys.add(k);
                    }
                }
                for (Map<String, Object> h : aliasHits(org, onto, type, ids, aliasKeys, r.entityId)) {
                    if (r.aliasCandidates.add((String) h.get("id")) && r.aliasSegment == null) {
                        r.aliasSegment = (String) m.get("segment_id");
                        r.aliasText = String.join(" / ", aliasesOf(m));
                    }
                }
            }
            byMention.put((String) m.get("id"), r);
            if (m.get("properties") instanceof Map<?, ?> mp) {
                for (Map.Entry<?, ?> pe : mp.entrySet()) {
                    if (pe.getValue() == null || ids.containsKey(String.valueOf(pe.getKey()))) {
                        continue;
                    }
                    Map<String, Object> pv = new LinkedHashMap<>();
                    pv.put("entity", r.target());
                    pv.put("property", String.valueOf(pe.getKey()));
                    pv.put("value", pe.getValue());
                    pv.put("kind", "extracted");
                    pv.put("asset_id", assetId);
                    pv.put("segment_id", m.get("segment_id"));
                    pv.put("mention_id", m.get("id"));
                    if (reliability != null) {
                        pv.put("reliability", reliability);
                    }
                    propertyValues.add(pv);
                }
            }
            if (m.get("segment_id") instanceof String sid) {
                if (r.firstSegment == null) {
                    r.firstSegment = sid;
                }
                r.segments.putIfAbsent(sid, surface);
            }
        }

        // 2. 关系
        List<Map<String, Object>> relations = new ArrayList<>();
        List<Map<String, Object>> evidence = new ArrayList<>();
        Map<String, Map<String, Object>> relTargets = new LinkedHashMap<>();
        Set<String> relationTypes = new LinkedHashSet<>();
        int skippedRelations = 0;
        for (Map<String, Object> a : assertions) {
            Resolution s = byMention.get((String) a.get("subject_mention_id"));
            Resolution o = byMention.get((String) a.get("object_mention_id"));
            Object[] fwd = a.get("relation_type") == null ? null : onto.forward((String) a.get("relation_type"));
            if (s == null || o == null || fwd == null || s == o) {
                continue;
            }
            String type = (String) fwd[0];
            if ((Boolean) fwd[1]) {
                Resolution t = s;
                s = o;
                o = t;
            }
            // 模型抽取的关系可能不符合本体的主客体类型约束（如 member_of(organization, organization)）：
            // 跳过这一条，不让整批写入被数据服务拒绝
            if (!onto.allows(type, s.type, o.type)) {
                skippedRelations++;
                continue;
            }
            relationTypes.add(type);
            String key = key(s) + "|" + type + "|" + key(o);
            String symKey = key(o) + "|" + type + "|" + key(s);
            Map<String, Object> target = relTargets.get(key);
            if (target == null && onto.symmetric(type)) {
                target = relTargets.get(symKey);
            }
            if (target == null) {
                String existing = s.entityId != null && o.entityId != null
                        ? existingRelation(s.entityId, o.entityId, type, onto.symmetric(type)) : null;
                if (existing != null) {
                    target = Map.of("id", existing);
                } else {
                    String ref = "r" + (relations.size() + 1);
                    Map<String, Object> rel = new LinkedHashMap<>();
                    rel.put("ref", ref);
                    rel.put("source", s.target());
                    rel.put("target", o.target());
                    rel.put("type", type);
                    rel.put("state", "system_discovered");
                    rel.put("machine_confidence", a.get("confidence"));
                    relations.add(rel);
                    target = Map.of("ref", ref);
                }
                relTargets.put(key, target);
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("relation", target);
            ev.put("asset_id", assetId);
            ev.put("segment_id", a.get("segment_id"));
            ev.put("assertion_id", a.get("id"));
            ev.put("source_family", family);
            ev.put("snippet", a.get("snippet"));
            evidence.add(ev);
        }

        // 2.5 实体出处：每个实体在本素材中一条证据，指向第一次提及的分段，摘要为提及所在的语句（最多 3 句）
        Map<String, String> segText = new HashMap<>();
        for (Map<String, Object> sg : segments) {
            if (sg.get("id") instanceof String sid && sg.get("text") instanceof String tx) {
                segText.put(sid, tx);
            }
        }
        int entityEvidence = 0;
        for (Resolution r : new LinkedHashSet<>(byMention.values())) {
            StringBuilder snip = new StringBuilder();
            int n = 0;
            for (Map.Entry<String, String> sm : r.segments.entrySet()) {
                String tx = segText.get(sm.getKey());
                if (tx == null || tx.isBlank() || n == 3) {
                    continue;
                }
                snip.append(n++ == 0 ? "" : " / ").append(around(tx.strip(), sm.getValue()));
            }
            Map<String, Object> ev = new LinkedHashMap<>();
            ev.put("entity", r.target());
            ev.put("asset_id", assetId);
            ev.put("segment_id", r.firstSegment);
            ev.put("source_family", family);
            ev.put("snippet", snip.length() > 1000 ? snip.substring(0, 1000) : snip.toString());
            evidence.add(ev);
            entityEvidence++;
        }

        // 3. 写入
        for (Resolution r : refs.values()) {
            List<String> al = r.aliases.stream().filter(x -> !x.equalsIgnoreCase(String.valueOf(r.newEntity.get("label")))).limit(MAX_ALIASES).toList();
            if (!al.isEmpty()) {
                r.newEntity.put("aliases", al);
            }
        }
        Map<String, String> refToId = new HashMap<>();
        Set<String> touchedRelations = new LinkedHashSet<>();
        if (!newEntities.isEmpty() || !relations.isEmpty() || !evidence.isEmpty() || !propertyValues.isEmpty()) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("reason", REASON_PREFIX + assetId);
            List<Map<String, Object>> entityChanges = new ArrayList<>(newEntities);
            Map<String, Map<String, Object>> updates = new LinkedHashMap<>();
            idAdditions.forEach((eid, add) -> {
                Map<String, Object> e = idTargets.get(eid);
                Map<String, Object> merged = new LinkedHashMap<>(e.get("identifiers") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of());
                merged.putAll(add);
                Map<String, Object> upd = new LinkedHashMap<>();
                upd.put("id", eid);
                upd.put("expected_version", e.get("version"));
                upd.put("identifiers", merged);
                updates.put(eid, upd);
            });
            aliasUpdates(byMention, idTargets, updates);
            entityChanges.addAll(updates.values());
            body.put("entities", entityChanges);
            body.put("relations", relations);
            body.put("evidence", evidence);
            if (!propertyValues.isEmpty()) {
                body.put("property_values", propertyValues);
            }
            // 幂等键带上请求内容的摘要：同样的请求重试时由数据服务去重；内容变了（如修复后重放死信）不会拿到上次缓存的 4xx 结果
            Map<String, Object> out = data.changes(body, "fusion:" + org + ":" + assetId + ":" + taskId + ":" + digest(body));
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> outE = (List<Map<String, Object>>) out.getOrDefault("entities", List.of());
            for (int i = 0; i < newEntities.size() && i < outE.size(); i++) {
                refToId.put((String) newEntities.get(i).get("ref"), (String) outE.get(i).get("id"));
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> outR = (List<Map<String, Object>>) out.getOrDefault("relations", List.of());
            for (int i = 0; i < relations.size() && i < outR.size(); i++) {
                refToId.put((String) relations.get(i).get("ref"), (String) outR.get(i).get("id"));
            }
            for (Map<String, Object> t : relTargets.values()) {
                touchedRelations.add(t.containsKey("id") ? (String) t.get("id") : refToId.get((String) t.get("ref")));
            }
            touchedRelations.remove(null);
        }
        refs.forEach((ref, r) -> r.entityId = refToId.get(ref));

        // 消歧依据与建议
        tx.executeWithoutResult(s -> {
            Instant now = clock.instant();
            for (Resolution r : new LinkedHashSet<>(byMention.values())) {
                if (r.entityId == null) {
                    continue;
                }
                jdbc.update("""
                        INSERT INTO biz_identity (org_id, entity_id, basis, updated_at) VALUES (?, ?, ?, ?)
                        ON CONFLICT (org_id, entity_id) DO UPDATE SET basis = CASE
                          WHEN biz_identity.basis = 'identifier' OR EXCLUDED.basis = 'identifier' THEN 'identifier'
                          WHEN biz_identity.basis = 'name' OR EXCLUDED.basis = 'name' THEN 'name' ELSE 'doubt' END, updated_at = EXCLUDED.updated_at""",
                        org, r.entityId, r.basis, Sql.ts(now));
                if (!r.mergeCandidates.isEmpty()) {
                    Map<String, Object> reason = new LinkedHashMap<>();
                    reason.put("reason", r.conflicts.isEmpty() ? "多个候选或类型不一致" : "名称相同但识别码冲突，未自动关联");
                    reason.put("keys", r.keys);
                    if (!r.conflicts.isEmpty()) {
                        reason.put("identifier_conflicts", r.conflicts);
                    }
                    suggest(org, "MERGE", r.entityId, r.mergeCandidates, reason, assetId);
                }
                // 按“实体 + 素材”记录本次的消歧依据：印证只取关系证据所在素材的依据，不再取实体历史上最强的依据（评审 Z10）
                jdbc.update("""
                        INSERT INTO biz_identity_asset (org_id, entity_id, asset_id, basis, updated_at) VALUES (?, ?, ?, ?, ?)
                        ON CONFLICT (org_id, entity_id, asset_id) DO UPDATE SET basis = EXCLUDED.basis, updated_at = EXCLUDED.updated_at""",
                        org, r.entityId, assetId, r.basis, Sql.ts(now));
                if (!r.publicNameMatches.isEmpty()) {
                    suggest(org, "PUBLIC_LINK", r.entityId, r.publicNameMatches, Map.of("reason", "与公共实体名称一致", "keys", r.keys),
                            assetId);
                }
                if (!r.aliasCandidates.isEmpty()) {
                    // 情报称两者为同一对象（又名、化名）：不自动合并，交分析员确认（doc/实体手工合并设计.md 第 9 节）
                    Map<String, Object> reason = new LinkedHashMap<>();
                    reason.put("reason", "情报称为同一对象的别名");
                    Map<String, Object> st = new LinkedHashMap<>();
                    st.put("aliases", r.aliasText);
                    String tx = r.aliasSegment == null ? null : segText.get(r.aliasSegment);
                    if (tx != null) {
                        st.put("snippet", around(tx.strip(), r.aliasText.split(" / ")[0]));
                    }
                    reason.put("alias_statement", st);
                    reason.put("keys", r.keys);
                    suggest(org, "MERGE", r.entityId, List.copyOf(r.aliasCandidates), reason, assetId);
                }
            }
        });

        // 4. 印证
        List<Corroborator.Result> results = new ArrayList<>();
        for (String rid : touchedRelations) {
            Corroborator.Result res = corroborator.relation(rid);
            results.add(res);
            if (res.changed()) {
                tx.executeWithoutResult(s -> outbound.enqueue("strength", rid, Map.of("relation_id", rid, "strength", res.strength())));
            }
        }

        // 4.5 可能同一目标（doc/实体手工合并设计.md 第 10 节）：本次涉及的人物、组织实体，异步检查
        List<String> similarIds = new LinkedHashSet<>(byMention.values()).stream().filter(r -> r.entityId != null && r.type != null
                && SIMILAR_TYPES.stream().anyMatch(t -> onto.isA(r.type, t))).map(r -> r.entityId).distinct().limit(MAX_SIMILAR_CHECKS).toList();
        if (!similarIds.isEmpty()) {
            tx.executeWithoutResult(s -> outbound.enqueue(SIMILAR_TASK, assetId, Map.of("entity_ids", similarIds, "asset_id", assetId)));
        }

        // 5. 规则
        Set<String> entityIds = new LinkedHashSet<>();
        Set<String> keys = new LinkedHashSet<>();
        Set<String> entityTypes = new LinkedHashSet<>();
        for (Resolution r : byMention.values()) {
            if (r.entityId != null) {
                entityIds.add(r.entityId);
            }
            keys.addAll(r.keys);
        }
        mentions.forEach(m -> {
            String t = onto.normalizeType((String) m.get("entity_type"));
            if (t != null) {
                entityTypes.add(t);
                entityTypes.addAll(onto.ancestors(t));
            }
        });
        StringBuilder text = new StringBuilder(asset.get("title") == null ? "" : asset.get("title") + "\n");
        Set<String> languages = new LinkedHashSet<>();
        for (Map<String, Object> s : segments) {
            if (text.length() < 200_000) {
                text.append(s.getOrDefault("text", "")).append('\n');
                if (s.get("translation") != null) {
                    text.append(s.get("translation")).append('\n');
                }
            }
            if (s.get("language") != null) {
                languages.add((String) s.get("language"));
            }
        }
        if (asset.get("language") != null) {
            languages.add((String) asset.get("language"));
        }
        List<double[]> points = new ArrayList<>();
        if (asset.get("geo") instanceof Map<?, ?> g) {
            points.add(new double[] {((Number) g.get("lat")).doubleValue(), ((Number) g.get("lng")).doubleValue()});
        }
        WatchIndex.Probe probe = new WatchIndex.Probe(entityIds, keys, text.toString(), points);
        Map<String, List<String>> watchers = watch.match(probe);

        Map<String, Object> facts = new LinkedHashMap<>();
        facts.put("text", text.toString());
        facts.put("language", languages);
        facts.put("source_type", asset.get("source_type"));
        facts.put("entity_type", entityTypes);
        facts.put("identifier", keys.stream().filter(k -> k.startsWith("id:")).map(k -> k.substring(3).toLowerCase()).toList());
        facts.put("relation_type", relationTypes);
        // 跨平台同发现（doc/跨平台同发现设计.md）：报道同一事件的平台数（含本条）。图谱已在上面写入，本条的证据可参与比较。
        // 取不到时不设这个字段（依赖它的条件不满足），不影响其他规则
        try {
            Object pc = data.sameEvent(assetId).get("platform_count");
            if (pc instanceof Number n) {
                facts.put("platform_count", n.intValue());
            }
        } catch (RuntimeException e) {
            log.warn("Same-event lookup failed for {}: {}", assetId, e.toString());
        }
        String title = asset.get("title") == null ? assetId : (String) asset.get("title");
        // 风险分记录用（不是规则字段）
        facts.put(com.basira.biz.rule.RiskScorer.TITLE, title);
        if (asset.get("captured_at") != null) {
            facts.put(com.basira.biz.rule.RiskScorer.CAPTURED_AT, asset.get("captured_at"));
        }
        Map<String, Object> subject = Map.of("type", "asset", "id", assetId, "title", title, "org_id", org);
        Instant at = asset.get("captured_at") == null ? clock.instant() : Instant.parse((String) asset.get("captured_at"));
        List<String> alerts = new ArrayList<>();
        // 规则执行的组织：组织素材只在本组织；公共素材在关注了它的组织
        List<String> orgs = Orgs.PUBLIC.equals(org)
                ? watchers.keySet().stream().filter(o -> !Orgs.isReserved(o) && !orgStatus.isDisabled(o)).toList() : List.of(org);
        for (String target : orgs) {
            List<String> reasons = watchers.getOrDefault(target, List.of());
            Runnable work = () -> {
                Map<String, Object> f = new LinkedHashMap<>(facts);
                f.put("watchlist_hit", !reasons.isEmpty());
                Map<String, Object> evidenceInfo = Map.of("asset_id", assetId, "task_id", taskId, "watchlist", reasons);
                alerts.addAll(rules.run("content", f, "asset:" + assetId, subject, title, evidenceInfo, at));
                for (Corroborator.Result res : results) {
                    Map<String, Object> cf = new LinkedHashMap<>();
                    cf.put("strength", res.strength());
                    cf.put("weighted_score", res.score());
                    cf.put("relation_type", relationTypes);
                    cf.put("watchlist_hit", !reasons.isEmpty());
                    alerts.addAll(rules.run("corroboration", cf, "relation:" + res.objectId(),
                            Map.of("type", "relation", "id", res.objectId(), "org_id", org), "关系 " + res.objectId() + "（" + res.strength() + "）",
                            Map.of("relation_id", res.objectId(), "strength", res.strength(), "asset_id", assetId), at));
                }
            };
            if (target.equals(org)) {
                work.run();
            } else {
                try {
                    orgScope.run(target, work);
                } catch (RuntimeException e) {
                    // 每个组织的规则独立执行，一个组织失败不影响其他组织（2.2）
                    log.warn("Rules for {} on public asset {} failed: {}", target, assetId, e.toString());
                }
            }
        }
        // 公共素材在没有关注它、但有带权重内容规则的组织中只打分（doc/风险分制设计.md 第 4 节）；告警仍只在关注它的组织产生
        if (Orgs.PUBLIC.equals(org) && riskScorer != null) {
            for (String target : riskScorer.orgs()) {
                if (orgs.contains(target) || Orgs.isReserved(target) || orgStatus.isDisabled(target)) {
                    continue;
                }
                try {
                    orgScope.run(target, () -> {
                        Map<String, Object> f = new LinkedHashMap<>(facts);
                        f.put("watchlist_hit", false);
                        rules.scoreOnly("content", f, "asset:" + assetId, at);
                    });
                } catch (RuntimeException e) {
                    log.warn("Risk score for {} on public asset {} failed: {}", target, assetId, e.toString());
                }
            }
        }

        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("mentions", mentions.size());
        stats.put("linked", linked);
        stats.put("suppressed_denied", suppressed);
        stats.put("created_entities", newEntities.size());
        stats.put("identifiers_added", idAdditions.values().stream().mapToInt(Map::size).sum());
        stats.put("created_relations", relations.size());
        stats.put("evidence", evidence.size());
        stats.put("property_values", propertyValues.size());
        stats.put("entity_evidence", entityEvidence);
        stats.put("skipped_relations", skippedRelations);
        stats.put("corroborated", results.size());
        stats.put("alerts", alerts.size());
        stats.put("notified_orgs", Orgs.PUBLIC.equals(org) ? orgs : List.of());
        return stats;
    }

    /** 请求内容的短摘要（16 位十六进制），用于幂等键。 */
    public static String digest(Object body) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(String.valueOf(body).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(h, 0, 8);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final java.util.regex.Pattern TOKEN_SPLIT = java.util.regex.Pattern.compile("[^\\p{L}\\p{N}]+");

    // ---- 可能同一目标（doc/实体手工合并设计.md 第 10 节） ----
    public static final String SIMILAR_TASK = "similar-entities";
    static final List<String> SIMILAR_TYPES = List.of("person", "organization");
    /** 相同即算迹象的属性；出生日期和国籍要都相同。 */
    static final List<String> SIMILAR_PROPERTIES = List.of("phone", "email", "website");
    static final List<String> SIMILAR_PAIR = List.of("date_of_birth", "nationality");
    static final int MAX_SIMILAR_CHECKS = 20;
    static final int MIN_SHARED_NEIGHBORS = 3;
    static final double MIN_NEIGHBOR_OVERLAP = 0.5;
    static final int MAX_NEIGHBOR_DEGREE = 200;

    /** 候选是否算"可能同一目标"；是则返回依据，否则返回 null。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> similarity(Map<String, Object> c) {
        Map<String, Object> props = c.get("shared_properties") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Map<String, Object> hit = new LinkedHashMap<>();
        for (String p : SIMILAR_PROPERTIES) {
            if (props.get(p) != null) {
                hit.put(p, props.get(p));
            }
        }
        if (SIMILAR_PAIR.stream().allMatch(p -> props.get(p) != null)) {
            SIMILAR_PAIR.forEach(p -> hit.put(p, props.get(p)));
        }
        int shared = c.get("shared_neighbor_count") instanceof Number n ? n.intValue() : 0;
        int a = c.get("neighbor_count") instanceof Number n ? n.intValue() : 0;
        int b = c.get("candidate_neighbor_count") instanceof Number n ? n.intValue() : 0;
        double overlap = a + b - shared <= 0 ? 0 : (double) shared / (a + b - shared);
        boolean byNeighbors = shared >= MIN_SHARED_NEIGHBORS && overlap >= MIN_NEIGHBOR_OVERLAP && !Boolean.TRUE.equals(c.get("directly_related"));
        if (hit.isEmpty() && !byNeighbors) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("entity_id", c.get("entity_id"));
        out.put("label", c.get("label"));
        if (!hit.isEmpty()) {
            out.put("shared_properties", hit);
        }
        if (byNeighbors) {
            out.put("shared_neighbors", c.get("shared_neighbors"));
            out.put("shared_neighbor_count", shared);
            out.put("overlap", Math.round(overlap * 100) / 100.0);
        }
        return out;
    }

    /** 异步任务：逐个检查实体，生成"可能同一目标"的合并建议（不自动合并）。 */
    public com.basira.biz.outbound.Outbound.Task similarTask() {
        return new com.basira.biz.outbound.Outbound.Task() {
            @Override
            public String kind() {
                return SIMILAR_TASK;
            }

            @Override
            @SuppressWarnings("unchecked")
            public void execute(String jobId, Map<String, Object> p) {
                String org = ContextHolder.require().orgId();
                List<String> props = new ArrayList<>(SIMILAR_PROPERTIES);
                props.addAll(SIMILAR_PAIR);
                for (String id : (List<String>) p.getOrDefault("entity_ids", List.of())) {
                    List<Map<String, Object>> found;
                    try {
                        found = data.similar(id, Map.of("properties", props, "min_shared_neighbors", MIN_SHARED_NEIGHBORS,
                                "max_neighbor_degree", MAX_NEIGHBOR_DEGREE));
                    } catch (DataClient.Rejected e) {
                        // 实体已被合并、否决或看不到；记下来，否则线上查不出为什么没有建议
                        log.info("similar-entities {} skipped: {}", id, e.getMessage());
                        continue;
                    }
                    List<Map<String, Object>> similar = new ArrayList<>();
                    for (Map<String, Object> c : found) {
                        Map<String, Object> s = similarity(c);
                        // 两者之间已有未处理的建议（任一方向）时不重复提出
                        if (s != null && jdbc.queryForObject("""
                                SELECT count(*) FROM biz_merge_suggestion WHERE kind = 'MERGE' AND status IN ('OPEN', 'PENDING_APPROVAL')
                                  AND ((entity_id = ? AND ? = ANY (candidate_ids)) OR (entity_id = ? AND ? = ANY (candidate_ids)))""",
                                Integer.class, id, s.get("entity_id"), s.get("entity_id"), id) == 0) {
                            similar.add(s);
                        }
                    }
                    log.info("similar-entities {}: {} found, {} suggested", id, found.size(), similar.size());
                    if (!similar.isEmpty()) {
                        Map<String, Object> reason = new LinkedHashMap<>();
                        reason.put("reason", "可能为同一对象");
                        reason.put("similar", similar);
                        tx.executeWithoutResult(st -> suggest(org, "MERGE", id, similar.stream().map(x -> (String) x.get("entity_id")).toList(),
                                reason, (String) p.get("asset_id")));
                    }
                }
            }
        };
    }

    /** 一个实体最多的别名数（本次素材带来的）。 */
    static final int MAX_ALIASES = 10;

    static List<String> aliasesOf(Map<String, Object> mention) {
        List<String> out = new ArrayList<>();
        if (mention.get("aliases") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof String s && !s.isBlank()) {
                    out.add(s.strip());
                }
            }
        }
        return out;
    }

    /** 别名按名称命中的本组织实体：类型兼容、未否决、未被合并、强识别码不冲突，排除 {@code except}。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> aliasHits(String org, Ontology onto, String type, Map<String, String> ids, List<String> aliasKeys,
                                                String except) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map<String, Object> c : data.resolve(aliasKeys, List.of(), null, false)) {
            Map<String, Object> e = (Map<String, Object>) c.get("entity");
            String id = (String) e.get("id");
            if (org.equals(e.get("org_id")) && !id.equals(except) && onto.compatible(type, (String) e.get("type"))
                    && !"denied".equals(e.get("state")) && e.get("merged_into") == null && conflicts(ids, e.get("identifiers")).isEmpty()) {
                out.putIfAbsent(id, e);
            }
        }
        return new ArrayList<>(out.values());
    }

    /** 已有实体补上别名：与补识别码合并为同一次修改；实体已有的名称和别名不重复写。 */
    @SuppressWarnings("unchecked")
    private void aliasUpdates(Map<String, Resolution> byMention, Map<String, Map<String, Object>> idTargets,
                              Map<String, Map<String, Object>> updates) {
        for (Resolution r : new LinkedHashSet<>(byMention.values())) {
            if (r.entityId == null || r.aliases.isEmpty()) {
                continue;
            }
            Map<String, Object> e = idTargets.containsKey(r.entityId) ? idTargets.get(r.entityId) : data.entity(r.entityId);
            Set<String> have = new LinkedHashSet<>();
            have.add(MatchKeys.nameKey(String.valueOf(e.get("label"))));
            List<String> aliases = new ArrayList<>(e.get("aliases") instanceof List<?> l ? (List<String>) l : List.of());
            aliases.forEach(a -> have.add(MatchKeys.nameKey(a)));
            int before = aliases.size();
            for (String a : r.aliases) {
                if (aliases.size() - before < MAX_ALIASES && have.add(MatchKeys.nameKey(a))) {
                    aliases.add(a);
                }
            }
            if (aliases.size() == before) {
                continue;
            }
            Map<String, Object> upd = updates.computeIfAbsent(r.entityId, k -> {
                Map<String, Object> u = new LinkedHashMap<>();
                u.put("id", k);
                u.put("expected_version", e.get("version"));
                return u;
            });
            upd.put("aliases", aliases);
        }
    }

    /**
     * 同一素材内的简称 → 全称提及。简称的词按顺序出现在全称里、末词相同（“Williams”“Hershel Williams” → “USS Hershel
     * "Woody" Williams”；“Trump” → “Donald Trump”，“Donald” 不算），类型一致或互为上下级，简称没有强识别码。
     * 地点不做（“Cuba” 不能并进 “Havana, Cuba”）。候选全称不止一个、且不是互为简称时不合并（“Williams” 遇到 John 和
     * Mary Williams）。
     */
    static Map<Map<String, Object>, Map<String, Object>> shortForms(Ontology onto, List<Map<String, Object>> mentions) {
        record Name(Map<String, Object> m, String type, List<String> tokens, String key) {
        }
        List<Name> names = new ArrayList<>();
        for (Map<String, Object> m : mentions) {
            String type = onto.normalizeType((String) m.get("entity_type"));
            String text = (String) m.get("text");
            if (type == null || text == null || onto.isA(type, "location")) {
                continue;
            }
            List<String> tokens = new ArrayList<>();
            for (String t : TOKEN_SPLIT.split(text)) {
                String n = MatchKeys.normalizeName(t);
                if (!n.isEmpty()) {
                    tokens.add(n);
                }
            }
            if (!tokens.isEmpty()) {
                names.add(new Name(m, type, tokens, String.join(" ", tokens)));
            }
        }
        Map<Map<String, Object>, Map<String, Object>> out = new java.util.IdentityHashMap<>();
        for (Name s : names) {
            if (String.join("", s.tokens).length() < 3 || !strongIds(onto, s.type, s.m.get("identifiers")).isEmpty()) {
                continue;
            }
            Map<String, Name> targets = new LinkedHashMap<>();
            for (Name l : names) {
                if (l.tokens.size() > s.tokens.size() && onto.compatible(s.type, l.type)
                        && l.tokens.get(l.tokens.size() - 1).equals(s.tokens.get(s.tokens.size() - 1))
                        && subsequence(s.tokens, l.tokens)) {
                    targets.putIfAbsent(l.key, l);
                }
            }
            Name best = null;
            for (Name l : targets.values()) {
                if (best == null || l.tokens.size() > best.tokens.size()) {
                    best = l;
                }
            }
            if (best == null) {
                continue;
            }
            Name b = best;
            if (targets.values().stream().allMatch(l -> l == b || (l.tokens.size() < b.tokens.size() && subsequence(l.tokens, b.tokens)))) {
                out.put(s.m, b.m);
            }
        }
        return out;
    }

    private static boolean subsequence(List<String> shortTokens, List<String> longTokens) {
        int i = 0;
        for (String t : longTokens) {
            if (i < shortTokens.size() && shortTokens.get(i).equals(t)) {
                i++;
            }
        }
        return i == shortTokens.size();
    }

    /** 长分段（如文档段落）只取提及前后各约 120 字；短分段原样返回。 */
    public static String around(String text, String mention) {
        if (text.length() <= 300) {
            return text;
        }
        int i = mention == null ? -1 : text.toLowerCase(java.util.Locale.ROOT).indexOf(mention.strip().toLowerCase(java.util.Locale.ROOT));
        if (i < 0) {
            return text.substring(0, 240) + "…";
        }
        int from = Math.max(0, i - 120);
        int to = Math.min(text.length(), i + mention.strip().length() + 120);
        return (from > 0 ? "…" : "") + text.substring(from, to) + (to < text.length() ? "…" : "");
    }

    private static String key(Resolution r) {
        return r.entityId != null ? r.entityId : r.ref;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> strongIds(Ontology onto, String type, Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            Set<String> allowed = onto.strongIdentifiers(type);
            ((Map<String, Object>) m).forEach((k, v) -> {
                if (v != null && allowed.contains(k.toLowerCase())) {
                    out.put(k.toLowerCase(), v.toString());
                }
            });
        }
        return out;
    }

    /** 2.4 的消歧规则。公共实体的识别码命中以 "id:" 前缀记在 publicNameMatches 中，由调用方填入 public_entity_id。 */
    @SuppressWarnings("unchecked")
    private Resolution resolve(String org, Ontology onto, String type, Map<String, String> ids, List<String> idKeys, String nameKey,
                               Map<String, Map<String, Object>> idTargets, Map<String, Map<String, String>> idAdditions) {
        Resolution r = new Resolution();
        r.basis = idKeys.isEmpty() ? "name" : "identifier";
        List<String> keys = new ArrayList<>(idKeys);
        if (nameKey != null) {
            keys.add(nameKey);
        }
        if (keys.isEmpty()) {
            return r;
        }
        List<Map<String, Object>> found = data.resolve(keys, List.of(), null, true);
        List<Map<String, Object>> ownDenied = new ArrayList<>();
        boolean deniedById = false;
        List<Map<String, Object>> ownId = new ArrayList<>();
        List<Map<String, Object>> ownName = new ArrayList<>();
        List<String> ownIncompatible = new ArrayList<>();
        String publicById = null;
        List<String> publicByName = new ArrayList<>();
        for (Map<String, Object> c : found) {
            Map<String, Object> e = (Map<String, Object>) c.get("entity");
            boolean compatible = onto.compatible(type, (String) e.get("type"));
            boolean idMatch = Boolean.TRUE.equals(c.get("identifier_match"));
            boolean own = org.equals(e.get("org_id"));
            if ("denied".equals(e.get("state"))) {
                // 已否决的实体只用于否决记忆，不参与关联和合并建议；识别码不同的同名实体不算同一对象
                if (own && compatible && (idMatch || conflicts(ids, e.get("identifiers")).isEmpty())) {
                    ownDenied.add(e);
                    deniedById |= idMatch;
                }
                continue;
            }
            if (own) {
                if (!compatible) {
                    ownIncompatible.add((String) e.get("id"));
                } else if (idMatch) {
                    ownId.add(e);
                } else {
                    ownName.add(e);
                }
            } else if (Orgs.PUBLIC.equals(e.get("org_id")) && compatible) {
                if (idMatch && publicById == null) {
                    publicById = (String) e.get("id");
                } else if (!idMatch) {
                    publicByName.add((String) e.get("id"));
                }
            }
        }
        // 否定条件优先（评审 Z10）：提及与候选在任一强识别码上取值不同，就不是同一个对象
        List<Map<String, Object>> nameConflicting = new ArrayList<>();
        for (Map<String, Object> e : ownName) {
            Map<String, List<String>> c = conflicts(ids, withPending(e, idAdditions));
            if (!c.isEmpty()) {
                r.conflicts.put((String) e.get("id"), c);
                nameConflicting.add(e);
            }
        }
        ownName.removeAll(nameConflicting);
        // 否决记忆（评审 Z49、R5-P08）：没有有效实体按识别码命中，而识别码命中了已否决的实体，
        // 或者只按名称命中了已否决的实体（没有同名的有效实体），说明分析员已判定它不成立，不再新建让它“复活”。
        // 分析员把实体恢复为 active 后，后续素材照常关联
        if (ownId.isEmpty() && !ownDenied.isEmpty()
                && (deniedById || (ownName.isEmpty() && nameConflicting.isEmpty() && ownIncompatible.isEmpty()))) {
            r.deniedEntityId = (String) ownDenied.get(0).get("id");
            return r;
        }
        if (!ownId.isEmpty()) {
            r.entityId = (String) ownId.get(0).get("id");
            r.type = (String) ownId.get(0).get("type");
            r.basis = "identifier";
            // 一个识别码命中、另一个识别码不同（如 IMO 相同而 MMSI 不同），或不同识别码命中不同实体：关联到第一个，但依据记为存疑
            Map<String, List<String>> c = conflicts(ids, withPending(ownId.get(0), idAdditions));
            if (!c.isEmpty() || ownId.size() > 1) {
                r.basis = "doubt";
                if (!c.isEmpty()) {
                    r.conflicts.put(r.entityId, c);
                }
                if (ownId.size() > 1) {
                    r.mergeCandidates = ownId.subList(1, ownId.size()).stream().map(e -> (String) e.get("id")).toList();
                }
            } else {
                addIdentifiers(ownId.get(0), ids, idTargets, idAdditions);
            }
            return r;
        }
        if (!nameConflicting.isEmpty()) {
            // 不自动关联：新建实体，并与同名但识别码冲突的实体生成合并建议（标“识别码冲突”），由审核员判断
            List<String> c = new ArrayList<>();
            nameConflicting.forEach(e -> c.add((String) e.get("id")));
            ownName.forEach(e -> c.add((String) e.get("id")));
            c.addAll(ownIncompatible);
            r.mergeCandidates = c;
            r.basis = "identifier";
            return r;
        }
        if (ownName.size() == 1 && ownIncompatible.isEmpty()) {
            r.entityId = (String) ownName.get(0).get("id");
            r.type = (String) ownName.get(0).get("type");
            r.basis = "name";
            addIdentifiers(ownName.get(0), ids, idTargets, idAdditions);
            return r;
        }
        if (ownName.size() > 1 && nameKey != null) {
            // 歧义名字不再每次新建（评审 Z47、R5-P02）：之前同名歧义新建的实体还在等审核员消歧（有未处理的合并建议），
            // 这次的提及挂到它上面，不再新建实体、不再开新建议
            List<String> pending = jdbc.queryForList("""
                    SELECT entity_id FROM biz_merge_suggestion WHERE org_id = ? AND kind = 'MERGE' AND status IN ('OPEN', 'PENDING_APPROVAL')
                      AND entity_id = ANY(?) AND jsonb_exists(reason->'keys', ?) ORDER BY created_at LIMIT 1""",
                    String.class, org, Sql.array(ownName.stream().map(e -> (String) e.get("id")).toList()), nameKey);
            if (!pending.isEmpty()) {
                Map<String, Object> e = ownName.stream().filter(x -> pending.get(0).equals(x.get("id"))).findFirst().orElseThrow();
                r.entityId = (String) e.get("id");
                r.type = (String) e.get("type");
                r.basis = "doubt";
                return r;
            }
        }
        if (ownName.size() > 1 || !ownIncompatible.isEmpty()) {
            List<String> c = new ArrayList<>();
            ownName.forEach(e -> c.add((String) e.get("id")));
            c.addAll(ownIncompatible);
            r.mergeCandidates = c;
            r.basis = "doubt";
        }
        if (publicById != null) {
            r.publicNameMatches = List.of("id:" + publicById);
        } else {
            r.publicNameMatches = publicByName;
        }
        return r;
    }

    /** 实体已有的识别码加上本批准备写回的识别码。 */
    private static Map<String, Object> withPending(Map<String, Object> e, Map<String, Map<String, String>> idAdditions) {
        Map<String, Object> out = new LinkedHashMap<>(e.get("identifiers") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of());
        out.putAll(idAdditions.getOrDefault((String) e.get("id"), Map.of()));
        return out;
    }

    /** 实体还没有的强识别码记为待写回。可信层的实体不由融合修改（需要审批），只关联不写回。 */
    private static void addIdentifiers(Map<String, Object> e, Map<String, String> ids, Map<String, Map<String, Object>> idTargets,
                                       Map<String, Map<String, String>> idAdditions) {
        if (ids.isEmpty() || "TRUSTED".equals(e.get("tier"))) {
            return;
        }
        Map<String, Object> have = withPending(e, idAdditions);
        String eid = (String) e.get("id");
        ids.forEach((k, v) -> {
            if (!have.containsKey(k)) {
                idAdditions.computeIfAbsent(eid, x -> new LinkedHashMap<>()).put(k, MatchKeys.normalizeIdentifier(v));
                idTargets.putIfAbsent(eid, e);
            }
        });
    }

    /** 提及与实体都有、但取值不同的强识别码：类型 → [提及中的值, 实体的值]（都已归一化后比较）。 */
    static Map<String, List<String>> conflicts(Map<String, String> mention, Object entityIds) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (!(entityIds instanceof Map<?, ?> em)) {
            return out;
        }
        mention.forEach((k, v) -> {
            Object ev = em.get(k);
            if (ev != null && !MatchKeys.normalizeIdentifier(v).equals(MatchKeys.normalizeIdentifier(ev.toString()))) {
                out.put(k, List.of(MatchKeys.normalizeIdentifier(v), ev.toString()));
            }
        });
        return out;
    }

    /** 同样两端、同类型的关系（对称关系不区分方向）。 */
    @SuppressWarnings("unchecked")
    private String existingRelation(String source, String target, String type, boolean symmetric) {
        Map<String, Object> g = data.subgraph(Map.of("seed_ids", List.of(source), "depth", 1, "relation_types", List.of(type),
                "max_nodes", 200));
        for (Map<String, Object> e : (List<Map<String, Object>>) g.getOrDefault("edges", List.of())) {
            if (!type.equals(e.get("type")) || "denied".equals(e.get("state"))) {
                continue;
            }
            boolean same = source.equals(e.get("source_entity_id")) && target.equals(e.get("target_entity_id"));
            boolean reversed = symmetric && target.equals(e.get("source_entity_id")) && source.equals(e.get("target_entity_id"));
            if (same || reversed) {
                return (String) e.get("id");
            }
        }
        return null;
    }

    private void suggest(String org, String kind, String entityId, List<String> candidates, Map<String, Object> reason, String assetId) {
        Integer open = jdbc.queryForObject("""
                SELECT count(*) FROM biz_merge_suggestion WHERE kind = ? AND entity_id = ? AND status IN ('OPEN', 'PENDING_APPROVAL')""",
                Integer.class, kind, entityId);
        if (open != null && open > 0) {
            return;
        }
        // 否决记忆（评审 Z49、R5-P08）：审核员已经拒绝过“这两个是同一目标”的候选不再提出；全部被拒绝过就不建建议
        List<String> rejected = jdbc.queryForList("""
                SELECT c FROM biz_merge_suggestion s, unnest(s.candidate_ids) c WHERE s.kind = ? AND s.status = 'REJECTED' AND s.entity_id = ?
                UNION SELECT s.entity_id FROM biz_merge_suggestion s WHERE s.kind = ? AND s.status = 'REJECTED' AND ? = ANY(s.candidate_ids)""",
                String.class, kind, entityId, kind, entityId);
        candidates = candidates.stream().filter(c -> !rejected.contains(c)).toList();
        if (candidates.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO biz_merge_suggestion (id, org_id, kind, entity_id, candidate_ids, reason, status, asset_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, 'OPEN', ?, ?, ?)""", Ids.next("MSG"), org, kind, entityId, Sql.array(candidates),
                Sql.jsonb(reason), assetId, Sql.ts(now), Sql.ts(now));
    }

    public List<Map<String, Object>> tasks(String status, int limit) {
        return jdbc.query("SELECT * FROM biz_fusion WHERE (?::text IS NULL OR status = ?) ORDER BY updated_at DESC LIMIT ?",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("type", "fusion.asset");
                    m.put("asset_id", rs.getString("asset_id"));
                    m.put("task_id", rs.getString("task_id"));
                    m.put("status", rs.getString("status"));
                    m.put("attempts", rs.getInt("attempts"));
                    m.put("stats", Sql.map(rs, "stats"));
                    m.put("error", rs.getString("error"));
                    m.put("updated_at", Sql.iso(rs, "updated_at"));
                    return m;
                }, status, status, Math.max(1, Math.min(200, limit)));
    }
}
