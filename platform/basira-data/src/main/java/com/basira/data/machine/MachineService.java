package com.basira.data.machine;

import com.basira.data.domain.DataErrors;
import com.basira.data.event.DataEvents;
import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.core.text.MatchKeys;
import com.basira.sdk.event.EventPublisher;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 机器层：模型引擎一次处理的全部结果（段、提及、断言、向量）。
 * 同一任务重复提交时整体覆盖（已被图谱证据引用时拒绝）；新任务把同一素材的旧任务结果标记为已被取代，旧结果不删除。
 */
public class MachineService {

    private com.basira.data.projection.ProjectionQueue projection;

    /** 投影登记（启用 ES / Neo4j 时）。 */
    public void setProjection(com.basira.data.projection.ProjectionQueue projection) {
        this.projection = projection;
    }

    private static final Pattern TASK_ID = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final Pattern TYPE = Pattern.compile("[a-z][a-z0-9_]{0,31}");
    private static final int MAX_ITEMS = 20_000;

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final Clock clock;

    public MachineService(JdbcTemplate jdbc, EventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.clock = clock;
    }

    /** {@code PUT /assets/{id}/machine-results/{task_id}}。 */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> store(String assetId, String taskId, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        if (!TASK_ID.matcher(taskId).matches()) {
            throw bad("task_id");
        }
        List<String> owner = jdbc.query("SELECT org_id FROM da_asset WHERE id = ? AND status IN ('STORED', 'PROCESSING', 'PROCESSED', 'FAILED') FOR UPDATE",
                (rs, i) -> rs.getString(1), assetId);
        if (owner.isEmpty() || !owner.get(0).equals(ctx.orgId())) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
        String model = str(in, "model_name");
        String modelVersion = str(in, "model_version");
        if (model == null || model.length() > 64 || modelVersion == null || modelVersion.length() > 32) {
            throw bad("model_name/model_version");
        }
        List<Map<String, Object>> segments = list(in, "segments");
        List<Map<String, Object>> mentions = list(in, "mentions");
        List<Map<String, Object>> assertions = list(in, "assertions");
        List<Map<String, Object>> embeddings = list(in, "embeddings");
        List<Map<String, Object>> speakers = in.get("speakers") == null ? List.of() : list(in, "speakers");
        Map<String, Object> processing = processing(in.get("processing"));
        if (speakers.size() > 100) {
            throw bad("speakers");
        }
        if (segments.size() + mentions.size() + assertions.size() + embeddings.size() > MAX_ITEMS) {
            throw bad("too many items");
        }

        // 同一任务重复提交：删除旧结果后重写；已被证据引用时拒绝
        List<String> existingTask = jdbc.query("SELECT asset_id FROM da_machine_task WHERE task_id = ?",
                (rs, i) -> rs.getString(1), taskId);
        if (!existingTask.isEmpty()) {
            if (!existingTask.get(0).equals(assetId)) {
                throw bad("task_id");
            }
            Integer refs = jdbc.queryForObject("""
                    SELECT count(*) FROM gr_evidence e
                    WHERE e.assertion_id IN (SELECT id FROM da_assertion WHERE task_id = ?)
                       OR e.segment_id IN (SELECT id FROM da_segment WHERE task_id = ?)""", Integer.class, taskId, taskId);
            if (refs != null && refs > 0) {
                throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.machine.referenced"));
            }
            jdbc.update("DELETE FROM da_embedding WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM da_speaker WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM da_assertion WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM da_mention WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM da_segment WHERE task_id = ?", taskId);
            jdbc.update("DELETE FROM da_machine_task WHERE task_id = ?", taskId);
        }
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO da_machine_task (task_id, org_id, asset_id, model_name, model_version, stored_at, counts, processing)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", taskId, ctx.orgId(), assetId, model, modelVersion, Sql.ts(now),
                Sql.jsonb(Map.of("segments", segments.size(), "mentions", mentions.size(),
                        "assertions", assertions.size(), "embeddings", embeddings.size())),
                processing == null ? null : Sql.jsonb(processing));

        Map<Integer, String> segIds = new HashMap<>();
        Map<Integer, String> segTexts = new HashMap<>();
        for (Map<String, Object> s : segments) {
            Integer seq = intOf(s.get("seq"));
            String text = str(s, "text");
            if (seq == null || text == null || segIds.containsKey(seq)) {
                throw bad("segments.seq/text");
            }
            String id = Ids.next("SEG");
            segIds.put(seq, id);
            segTexts.put(seq, text);
            jdbc.update("""
                    INSERT INTO da_segment (id, org_id, asset_id, task_id, model_name, model_version, seq, start_ms, end_ms,
                      speaker_label, text, language, confidence, translation, translation_lang, page, translations, origin)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, ctx.orgId(), assetId, taskId, model,
                    modelVersion, seq, longOf(s.get("start_ms")), longOf(s.get("end_ms")), cut(str(s, "speaker_label"), 32),
                    text, cut(str(s, "language"), 8), floatOf(s.get("confidence")), str(s, "translation"),
                    cut(str(s, "translation_lang"), 8), intOf(s.get("page")) != null && intOf(s.get("page")) >= 1 ? intOf(s.get("page")) : null,
                    translations(s), origin(str(s, "origin")));
        }
        Map<String, String> mentionIds = new HashMap<>();
        for (Map<String, Object> m : mentions) {
            String ref = str(m, "ref");
            String text = str(m, "text");
            String type = str(m, "entity_type");
            if (ref == null || text == null || type == null || !TYPE.matcher(type).matches() || mentionIds.containsKey(ref)) {
                throw bad("mentions.ref/text/entity_type");
            }
            Map<String, String> identifiers = new LinkedHashMap<>();
            if (m.get("identifiers") instanceof Map<?, ?> ids) {
                ids.forEach((k, v) -> identifiers.put(String.valueOf(k), String.valueOf(v)));
            }
            List<String> keys;
            try {
                keys = new ArrayList<>(MatchKeys.keys(text, null, identifiers));
            } catch (IllegalArgumentException e) {
                throw bad("mentions.identifiers");
            }
            String id = Ids.next("MEN");
            mentionIds.put(ref, id);
            jdbc.update("""
                    INSERT INTO da_mention (id, org_id, asset_id, task_id, segment_id, text, entity_type, identifiers, match_keys,
                      char_start, char_end, confidence, model_version, properties, aliases)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, ctx.orgId(), assetId, taskId,
                    segment(segIds, m.get("segment_seq")), text, type, Sql.jsonb(identifiers), Sql.array(keys),
                    intOf(m.get("char_start")), intOf(m.get("char_end")), floatOf(m.get("confidence")), modelVersion,
                    Sql.jsonb(mentionProperties(m.get("properties"))), Sql.array(mentionAliases(m.get("aliases"))));
        }
        for (Map<String, Object> a : assertions) {
            String subject = mentionIds.get(str(a, "subject_ref"));
            String object = mentionIds.get(str(a, "object_ref"));
            String type = str(a, "relation_type");
            if (subject == null || object == null || type == null || !TYPE.matcher(type).matches()) {
                throw bad("assertions.subject_ref/object_ref/relation_type");
            }
            // 片段是否逐字出自该分段原文（评审 Z38）：由本服务核对，位置只在与原文一致时保存
            String snippet = str(a, "snippet");
            String segText = segTexts.get(intOf(a.get("segment_seq")));
            boolean verified = snippet != null && segText != null && segText.contains(snippet);
            Integer start = intOf(a.get("snippet_start"));
            Integer end = intOf(a.get("snippet_end"));
            if (!verified || start == null || end == null || start < 0 || end > segText.length() || start > end
                    || !segText.substring(start, end).equals(snippet)) {
                int at = verified ? segText.indexOf(snippet) : -1;
                start = at < 0 ? null : at;
                end = at < 0 ? null : at + snippet.length();
            }
            jdbc.update("""
                    INSERT INTO da_assertion (id, org_id, asset_id, task_id, segment_id, subject_mention_id, object_mention_id,
                      relation_type, snippet, snippet_translated, confidence, model_version, snippet_start, snippet_end, snippet_verified,
                      method_tags)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", Ids.next("ASR"), ctx.orgId(), assetId, taskId,
                    segment(segIds, a.get("segment_seq")), subject, object, type, snippet,
                    str(a, "snippet_translated"), floatOf(a.get("confidence")), modelVersion, start, end,
                    snippet == null ? null : verified, Sql.array(methodTags(a.get("method_tags"))));
        }
        Map<String, Integer> dims = new HashMap<>();
        for (Map<String, Object> e : embeddings) {
            String segId = segment(segIds, e.get("segment_seq"));
            String embModel = str(e, "model_name");
            if (segId == null || embModel == null || !(e.get("vector") instanceof List<?> vec) || vec.isEmpty() || vec.size() > 4096) {
                throw bad("embeddings");
            }
            Integer prev = dims.putIfAbsent(embModel, vec.size());
            if (prev != null && prev != vec.size()) {
                throw bad("embeddings.dims");
            }
            StringBuilder v = new StringBuilder("{");
            for (int i = 0; i < vec.size(); i++) {
                if (!(vec.get(i) instanceof Number n) || !Float.isFinite(n.floatValue())) {
                    throw bad("embeddings.vector");
                }
                v.append(i == 0 ? "" : ",").append(n.floatValue());
            }
            v.append('}');
            jdbc.update("""
                    INSERT INTO da_embedding (id, org_id, owner_type, owner_id, task_id, model_name, dims, embedding)
                    VALUES (?, ?, 'segment', ?, ?, ?, ?, ?::real[])""", Ids.next("EMB"), ctx.orgId(), segId, taskId, embModel,
                    vec.size(), v.toString());
        }

        java.util.Set<String> labels = new java.util.HashSet<>();
        for (Map<String, Object> sp : speakers) {
            String label = str(sp, "label");
            if (label == null || label.isBlank() || label.length() > 32 || !labels.add(label)) {
                throw bad("speakers.label");
            }
            List<Map<String, Object>> cands = new ArrayList<>();
            if (sp.get("candidates") instanceof List<?> cl) {
                if (cl.size() > 5) {
                    throw bad("speakers.candidates");
                }
                for (Object o : cl) {
                    if (!(o instanceof Map<?, ?> c) || !(c.get("voiceprint_id") instanceof String vp)
                            || !(c.get("score") instanceof Number sc) || sc.doubleValue() < 0 || sc.doubleValue() > 1) {
                        throw bad("speakers.candidates");
                    }
                    Map<String, Object> cm = new LinkedHashMap<>();
                    cm.put("voiceprint_id", vp);
                    cm.put("entity_id", c.get("entity_id") instanceof String e ? e : null);
                    cm.put("label", c.get("label") instanceof String l ? cut(l, 200) : null);
                    cm.put("score", Math.round(sc.doubleValue() * 10000) / 10000.0);
                    cands.add(cm);
                }
            }
            Integer count = intOf(sp.get("segment_count"));
            jdbc.update("""
                    INSERT INTO da_speaker (id, org_id, asset_id, task_id, label, total_ms, segment_count, candidates)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)""", Ids.next("SPK"), ctx.orgId(), assetId, taskId, label,
                    longOf(sp.get("total_ms")), count == null ? 0 : count, Sql.jsonb(cands));
        }

        // 旧任务标记为已被取代（不删除：图谱证据可能引用它们，溯源链不能断）
        List<String> older = jdbc.query("""
                SELECT task_id FROM da_machine_task WHERE asset_id = ? AND task_id <> ? AND superseded_by IS NULL""",
                (rs, i) -> rs.getString(1), assetId, taskId);
        for (String t : older) {
            jdbc.update("UPDATE da_machine_task SET superseded_by = ? WHERE task_id = ?", taskId, t);
            jdbc.update("UPDATE da_segment SET superseded_by = ? WHERE task_id = ? AND superseded_by IS NULL", taskId, t);
            jdbc.update("UPDATE da_mention SET superseded_by = ? WHERE task_id = ? AND superseded_by IS NULL", taskId, t);
            jdbc.update("UPDATE da_assertion SET superseded_by = ? WHERE task_id = ? AND superseded_by IS NULL", taskId, t);
            jdbc.update("UPDATE da_speaker SET superseded_by = ? WHERE task_id = ? AND superseded_by IS NULL", taskId, t);
        }
        // 旧结果融合写入图谱的机器证据作废：素材图谱只反映当前的处理结果（如修改转写后重新抽取，旧文字抽出的实体、关系不再算这份素材的证据）。
        // 分析员手工添加的证据和说话人身份确认的证据保留。
        String voidReason = "重新处理，被任务 " + taskId + " 的结果取代";
        List<String[]> voidedRows = older.isEmpty() ? List.of() : jdbc.query("""
                UPDATE gr_evidence SET voided_at = ?, voided_by = 'system', void_reason = ?
                WHERE asset_id = ? AND kind = 'machine' AND voided_at IS NULL
                  AND (segment_id IN (SELECT id FROM da_segment WHERE task_id = ANY (?::text[]))
                       OR assertion_id IN (SELECT id FROM da_assertion WHERE task_id = ANY (?::text[])))
                RETURNING id, relation_id, entity_id""", (rs, i) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)},
                Sql.ts(now), voidReason, assetId, Sql.array(older), Sql.array(older));
        int voided = voidedRows.size();
        if (voided > 0) {
            // 证据作废也是图谱变化（评审 Z34）：业务服务据此重新印证受影响的关系。证据归零的关系不在这里撤销——
            // 新结果的融合随后会把证据补回来；宽限期后仍没有证据的由维护任务撤销。
            List<Map<String, Object>> changed = new ArrayList<>();
            Set<String> seen = new java.util.HashSet<>();
            for (String[] v : voidedRows) {
                String type = v[1] != null ? "relation" : "entity";
                String oid = v[1] != null ? v[1] : v[2];
                if (oid != null && seen.add(oid)) {
                    Map<String, Object> o = graphRows.object(type, oid, false);
                    if (o != null) {
                        changed.add(com.basira.data.graph.GraphRows.ref(type, o));
                    }
                }
            }
            graphRows.graphChanged(changed, voidedRows.stream().map(v -> v[0]).toList(), voidReason);
        }
        // 旧提及抽出的属性值不在这里撤回（评审 R5-P04，2026-12-29 改）：模型输出有波动，新结果漏掉的值保留；
        // 新结果给出不同的值时，融合写入新值的同时撤回旧值（PropertyValues.supersedeExtracted）
        // 明确重新转写（不是按人工修订处理）后，转写修订失效
        if (!EDITED_MODEL.equals(model)) {
            jdbc.update("UPDATE da_transcript_revision SET superseded_at = ? WHERE asset_id = ? AND superseded_at IS NULL",
                    Sql.ts(now), assetId);
        }
        // 上传时没选源语种的素材：用识别出的主要语种（按文字量）补上，列表的语种筛选和显示才有意义
        jdbc.update("""
                UPDATE da_asset SET status = 'PROCESSED', language = coalesce(language, ?), version = version + 1, updated_at = ?
                WHERE id = ?""", dominantLanguage(segments), Sql.ts(now), assetId);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("asset_id", assetId);
        data.put("task_id", taskId);
        data.put("model_name", model);
        data.put("model_version", modelVersion);
        data.put("superseded_tasks", older);
        data.put("voided_evidence", voided);
        data.put("counts", Map.of("segments", segments.size(), "mentions", mentions.size(), "assertions", assertions.size()));
        events.publish(DataEvents.TOPIC, assetId, "data.machine.stored", data);
        if (projection != null) {
            projection.asset(assetId);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("task_id", taskId);
        r.put("segments", segIds.size());
        r.put("mentions", mentionIds.size());
        r.put("assertions", assertions.size());
        r.put("embeddings", embeddings.size());
        r.put("speakers", speakers.size());
        r.put("superseded_tasks", older);
        return r;
    }

    // ---------------------------------------------------------------- 读取

    @Transactional(readOnly = true)
    /** 各段语种按文字长度加权的多数；没有语种时为空。 */
    static String dominantLanguage(List<Map<String, Object>> segments) {
        Map<String, Integer> weight = new HashMap<>();
        for (Map<String, Object> s : segments) {
            Object l = s.get("language");
            Object t = s.get("text");
            if (l instanceof String lang && !lang.isBlank() && lang.length() <= 8) {
                weight.merge(lang, t instanceof String text ? text.length() : 1, Integer::sum);
            }
        }
        return weight.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    /** 段落的文字来源；不认识的值不保存。 */
    private static String origin(String o) {
        return "ocr".equals(o) || "ocr_image".equals(o) || "text".equals(o) ? o : null;
    }

    /** 按人工修订转写处理的流水线写入的结果（模型名 {@code pipeline:audio.edited}）。 */
    static final String EDITED_MODEL = "pipeline:audio.edited";
    private static final int MAX_EDIT_TEXT = 4000;

    /** {@code GET /assets/{id}/transcript}：有效的转写修订；没有时 404。 */
    @Transactional(readOnly = true)
    public Map<String, Object> transcript(String assetId) {
        visible(assetId);
        Map<String, Object> r = activeRevision(assetId);
        if (r == null) {
            throw new BasiraException(DataErrors.OBJECT_NOT_FOUND);
        }
        return r;
    }

    private Map<String, Object> activeRevision(String assetId) {
        List<Map<String, Object>> rows = jdbc.query("""
                SELECT * FROM da_transcript_revision WHERE asset_id = ? AND superseded_at IS NULL ORDER BY version DESC LIMIT 1""",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("id", rs.getString("id"));
                    m.put("asset_id", rs.getString("asset_id"));
                    m.put("version", rs.getInt("version"));
                    m.put("segments", Sql.list(rs, "segments"));
                    m.put("edited_seqs", java.util.Arrays.asList((Integer[]) rs.getArray("edited_seqs").getArray()));
                    m.put("reason", rs.getString("reason"));
                    m.put("created_by", rs.getString("created_by"));
                    m.put("created_at", Sql.iso(rs, "created_at"));
                    return m;
                }, assetId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 素材当前有效修订的版本号；没有为 0。 */
    public int transcriptVersion(String assetId) {
        Integer v = jdbc.queryForObject("SELECT coalesce(max(version), 0) FROM da_transcript_revision WHERE asset_id = ? AND superseded_at IS NULL",
                Integer.class, assetId);
        return v == null ? 0 : v;
    }

    /**
     * {@code POST /assets/{id}/transcript}：人工修订音频转写（业务服务检查用户权限后代为写入，{@code actor_id} 为操作人）。
     * {@code edits: [{seq, text?, speaker_label?}]} 相对当前转写（有效修订，没有时为当前处理结果）逐段修改；时间不能改。
     * 说话人只能改为本录音已有的说话人。{@code expected_version} 为当前修订版本（没有修订时为 0）。处理中的素材不能修改。
     */
    @Transactional
    public Map<String, Object> editTranscript(String assetId, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        List<Object[]> a = jdbc.query("SELECT org_id, source_type, status FROM da_asset WHERE id = ? FOR UPDATE",
                (rs, i) -> new Object[] {rs.getString(1), rs.getString(2), rs.getString(3)}, assetId);
        if (a.isEmpty() || !ctx.orgId().equals(a.get(0)[0])) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
        if (!"audio".equals(a.get(0)[1])) {
            throw bad("source_type");
        }
        if (!Set.of("PROCESSED", "FAILED").contains((String) a.get(0)[2])) {
            throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.transcript.state", a.get(0)[2]));
        }
        String reason = str(in, "reason");
        String actor = str(in, "actor_id");
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw bad("reason");
        }
        if (actor == null || actor.length() > 40) {
            throw bad("actor_id");
        }
        Map<String, Object> active = activeRevision(assetId);
        int current = active == null ? 0 : (Integer) active.get("version");
        Integer expected = intOf(in.get("expected_version"));
        if (expected == null || expected != current) {
            throw new BasiraException(DataErrors.VERSION_CONFLICT, Map.of("version", current));
        }
        // 当前转写
        List<Map<String, Object>> base = new ArrayList<>();
        if (active != null) {
            for (Object o : (List<?>) active.get("segments")) {
                base.add(new LinkedHashMap<>((Map<String, Object>) o));
            }
        } else {
            for (Map<String, Object> sg : segments(assetId, false)) {
                Map<String, Object> m = new LinkedHashMap<>();
                for (String k : List.of("seq", "start_ms", "end_ms", "speaker_label", "text", "language")) {
                    m.put(k, sg.get(k));
                }
                base.add(m);
            }
        }
        if (base.isEmpty()) {
            throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.transcript.empty"));
        }
        Map<Integer, Map<String, Object>> bySeq = new LinkedHashMap<>();
        java.util.Set<String> labels = new java.util.HashSet<>();
        for (Map<String, Object> m : base) {
            bySeq.put(intOf(m.get("seq")), m);
            if (m.get("speaker_label") instanceof String l) {
                labels.add(l);
            }
        }
        jdbc.query("SELECT label FROM da_speaker WHERE asset_id = ? AND superseded_by IS NULL", rs -> {
            labels.add(rs.getString(1));
        }, assetId);
        List<Map<String, Object>> edits = list(in, "edits");
        if (edits.isEmpty() || edits.size() > MAX_ITEMS) {
            throw bad("edits");
        }
        java.util.TreeSet<Integer> changed = new java.util.TreeSet<>();
        for (Map<String, Object> e : edits) {
            Integer seq = intOf(e.get("seq"));
            Map<String, Object> m = seq == null ? null : bySeq.get(seq);
            if (m == null) {
                throw bad("edits.seq");
            }
            if (e.containsKey("text")) {
                String t = e.get("text") instanceof String x ? x.strip() : null;
                if (t == null || t.isEmpty() || t.length() > MAX_EDIT_TEXT) {
                    throw bad("edits.text");
                }
                if (!t.equals(m.get("text"))) {
                    m.put("text", t);
                    changed.add(seq);
                }
            }
            if (e.containsKey("speaker_label")) {
                String l = e.get("speaker_label") instanceof String x ? x : null;
                if (l == null || !labels.contains(l)) {
                    throw bad("edits.speaker_label");
                }
                if (!l.equals(m.get("speaker_label"))) {
                    m.put("speaker_label", l);
                    changed.add(seq);
                }
            }
        }
        if (changed.isEmpty()) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.transcript.unchanged"));
        }
        java.util.TreeSet<Integer> allEdited = new java.util.TreeSet<>(changed);
        if (active != null) {
            for (Object o : (List<?>) active.get("edited_seqs")) {
                allEdited.add(intOf(o));
            }
        }
        Instant now = clock.instant();
        String id = Ids.next("TRV");
        int version = current + 1;
        jdbc.update("UPDATE da_transcript_revision SET superseded_at = ? WHERE asset_id = ? AND superseded_at IS NULL", Sql.ts(now), assetId);
        jdbc.update("""
                INSERT INTO da_transcript_revision (id, org_id, asset_id, version, segments, edited_seqs, reason, created_by, created_at)
                VALUES (?, ?, ?, ?, ?::jsonb, ?::int[], ?, ?, ?)""", id, ctx.orgId(), assetId, version, Sql.jsonb(base),
                "{" + String.join(",", allEdited.stream().map(String::valueOf).toList()) + "}", reason.strip(), actor, Sql.ts(now));
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("asset_id", assetId);
        ev.put("revision_id", id);
        ev.put("version", version);
        ev.put("edited_seqs", List.copyOf(changed));
        ev.put("actor_id", actor);
        events.publish(DataEvents.TOPIC, assetId, "data.transcript.revised", ev);
        Map<String, Object> out = new LinkedHashMap<>(activeRevision(assetId));
        out.put("changed_seqs", List.copyOf(changed));
        return out;
    }

    public List<Map<String, Object>> segments(String assetId, boolean all) {
        visible(assetId);
        return jdbc.query("SELECT * FROM da_segment WHERE asset_id = ?" + (all ? "" : " AND superseded_by IS NULL")
                + " ORDER BY task_id, seq", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("task_id", rs.getString("task_id"));
            m.put("model_name", rs.getString("model_name"));
            m.put("model_version", rs.getString("model_version"));
            m.put("seq", rs.getInt("seq"));
            m.put("start_ms", Sql.lng(rs, "start_ms"));
            m.put("end_ms", Sql.lng(rs, "end_ms"));
            m.put("page", rs.getObject("page") == null ? null : rs.getInt("page"));
            m.put("speaker_label", rs.getString("speaker_label"));
            m.put("text", rs.getString("text"));
            m.put("language", rs.getString("language"));
            m.put("confidence", Sql.dbl(rs, "confidence"));
            m.put("translation", rs.getString("translation"));
            m.put("translation_lang", rs.getString("translation_lang"));
            m.put("translations", Sql.map(rs, "translations"));
            m.put("origin", rs.getString("origin") == null ? "text" : rs.getString("origin"));
            m.put("superseded_by", rs.getString("superseded_by"));
            return m;
        }, assetId);
    }

    /** 说话人和声音相似的候选（“声音相似，待确认”）。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> speakers(String assetId, boolean all) {
        visible(assetId);
        List<Map<String, Object>> out = jdbc.query("SELECT * FROM da_speaker WHERE asset_id = ?" + (all ? "" : " AND superseded_by IS NULL")
                + " ORDER BY task_id, label", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("task_id", rs.getString("task_id"));
            m.put("label", rs.getString("label"));
            m.put("total_ms", Sql.lng(rs, "total_ms"));
            m.put("segment_count", rs.getInt("segment_count"));
            m.put("candidates", Sql.parse(rs.getString("candidates")));
            m.put("superseded_by", rs.getString("superseded_by"));
            return m;
        }, assetId);
        Map<String, Map<String, Object>> ids = new HashMap<>();
        jdbc.query("SELECT * FROM da_speaker_identity WHERE asset_id = ? AND status = 'ACTIVE'", rs -> {
            ids.put(rs.getString("label"), identity(rs));
        }, assetId);
        for (Map<String, Object> m : out) {
            Map<String, Object> id = ids.get((String) m.get("label"));
            if (id == null) {
                m.put("identity", null);
                continue;
            }
            Map<String, Object> view = new LinkedHashMap<>(id);
            // 重新处理后该说话人的候选里不再有确认的实体（例如标签对应的人变了）：待复核，界面不替换标签
            view.put("current", candidateOf(m.get("candidates"), (String) id.get("entity_id")) != null);
            m.put("identity", view);
        }
        return out;
    }

    private static Map<String, Object> identity(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("label", rs.getString("label"));
        m.put("entity_id", rs.getString("entity_id"));
        m.put("entity_label", rs.getString("entity_label"));
        m.put("voiceprint_id", rs.getString("voiceprint_id"));
        m.put("score", Sql.dbl(rs, "score"));
        m.put("reason", rs.getString("reason"));
        m.put("status", rs.getString("status"));
        m.put("confirmed_by", rs.getString("confirmed_by"));
        m.put("confirmed_at", Sql.instant(rs, "confirmed_at"));
        m.put("revoked_by", rs.getString("revoked_by"));
        m.put("revoked_at", Sql.instant(rs, "revoked_at"));
        m.put("revoke_reason", rs.getString("revoke_reason"));
        m.put("evidence_ids", Sql.strings(rs, "evidence_ids"));
        return m;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> candidateOf(Object candidates, String entityId) {
        if (entityId == null || !(candidates instanceof List<?> l)) {
            return null;
        }
        for (Object c : l) {
            if (c instanceof Map<?, ?> cm && entityId.equals(cm.get("entity_id"))) {
                return (Map<String, Object>) cm;
            }
        }
        return null;
    }

    /** 与图谱的衔接（确认说话人身份时写证据、通联关系）。 */
    private com.basira.data.graph.GraphService graph;
    private com.basira.data.graph.GraphRows graphRows;
    private com.basira.data.ontology.OntologyStore ontology;

    public void setGraph(com.basira.data.graph.GraphService graph, com.basira.data.graph.GraphRows graphRows,
                         com.basira.data.ontology.OntologyStore ontology) {
        this.graph = graph;
        this.graphRows = graphRows;
        this.ontology = ontology;
    }

    static final String SPEAKER_RELATION = "communicates_with";
    private static final int SNIPPET_MAX = 1000;

    /**
     * {@code PUT /assets/{id}/speakers/{label}/identity}：分析员把说话人确认为声纹候选中的实体（业务服务代为写入，
     * {@code actor_id} 为操作人，{@code source_family} 由业务服务按素材来源类型给出）。只能确认当前结果中该说话人的候选；
     * 已有有效确认时先撤销再确认。
     * <p>同一事务中写入图谱：① 该实体的证据（这条录音、该说话人的发言）；② 与同一录音中其他已确认（仍有效）的说话人之间的
     * “通联”候选关系（已有未失效的同类关系时只追加证据）及其证据。证据 ID 记在确认上，撤销时作废。
     */
    @Transactional
    public Map<String, Object> confirmSpeaker(String assetId, String label, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        ownAsset(ctx, assetId);
        String entityId = str(in, "entity_id");
        String reason = str(in, "reason");
        String actor = str(in, "actor_id");
        String family = str(in, "source_family");
        if (entityId == null || entityId.length() > 40) {
            throw bad("entity_id");
        }
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw bad("reason");
        }
        if (actor == null || actor.length() > 40) {
            throw bad("actor_id");
        }
        if (family == null) {
            throw bad("source_family");
        }
        Map<String, Object> speakers = currentCandidates(assetId);
        if (!speakers.containsKey(label)) {
            throw new BasiraException(DataErrors.OBJECT_NOT_FOUND);
        }
        Map<String, Object> c = candidateOf(speakers.get(label), entityId);
        if (c == null) {
            throw bad("entity_id");
        }
        List<String> entityType = jdbc.query("SELECT type FROM gr_entity WHERE id = ? AND state NOT IN ('merged', 'denied')",
                (rs, i) -> rs.getString(1), entityId);
        if (entityType.isEmpty()) {
            throw bad("entity_id");
        }
        Integer active = jdbc.queryForObject("SELECT count(*) FROM da_speaker_identity WHERE asset_id = ? AND label = ? AND status = 'ACTIVE'",
                Integer.class, assetId, label);
        if (active != null && active > 0) {
            throw new BasiraException(DataErrors.OBJECT_STATE);
        }
        String id = Ids.next("SPI");
        String entityLabel = c.get("label") instanceof String l && !l.isBlank() ? l : entityId;
        entityLabel = entityLabel.length() > 500 ? entityLabel.substring(0, 500) : entityLabel;
        Double score = c.get("score") instanceof Number n ? n.doubleValue() : null;
        jdbc.update("""
                INSERT INTO da_speaker_identity (id, org_id, asset_id, label, entity_id, entity_label, voiceprint_id, score, reason,
                  status, confirmed_by, confirmed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?)""",
                id, ctx.orgId(), assetId, label, entityId, entityLabel,
                c.get("voiceprint_id") instanceof String v ? v : null, score, reason.strip(), actor, Sql.ts(clock.instant()));

        // ---- 写入图谱
        Lines mine = lines(assetId, label);
        List<Map<String, Object>> evidence = new ArrayList<>();
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("entity", Map.of("id", entityId));
        ev.put("asset_id", assetId);
        ev.put("segment_id", mine.firstSegment());
        ev.put("source_family", family);
        ev.put("kind", "speaker");
        ev.put("snippet", clip("[" + label + " → " + entityLabel + "] " + mine.text()));
        evidence.add(ev);
        List<Map<String, Object>> relations = new ArrayList<>();
        List<String> partners = new ArrayList<>();
        for (Map<String, Object> p : jdbc.query("""
                SELECT id, label, entity_id, entity_label FROM da_speaker_identity
                WHERE asset_id = ? AND status = 'ACTIVE' AND label <> ? AND entity_id <> ? ORDER BY confirmed_at""",
                (rs, i) -> Map.<String, Object>of("id", rs.getString(1), "label", rs.getString(2), "entity_id", rs.getString(3),
                        "entity_label", rs.getString(4)), assetId, label, entityId)) {
            String otherLabel = (String) p.get("label");
            String other = (String) p.get("entity_id");
            if (candidateOf(speakers.get(otherLabel), other) == null || !relationAllowed(entityType.get(0), other)) {
                continue; // 待复核的确认、本体不允许的类型组合不生成关系
            }
            Object target;
            List<String> existing = jdbc.query("""
                    SELECT id FROM gr_relation WHERE org_id = ? AND type = ? AND state NOT IN ('denied', 'expired', 'revoked')
                      AND ((source_entity_id = ? AND target_entity_id = ?) OR (source_entity_id = ? AND target_entity_id = ?))
                    ORDER BY created_at LIMIT 1""", (rs, i) -> rs.getString(1),
                    ctx.orgId(), SPEAKER_RELATION, entityId, other, other, entityId);
            if (existing.isEmpty()) {
                String ref = "r" + relations.size();
                Map<String, Object> rel = new LinkedHashMap<>();
                rel.put("ref", ref);
                rel.put("source", Map.of("id", entityId));
                rel.put("target", Map.of("id", other));
                rel.put("type", SPEAKER_RELATION);
                rel.put("state", "system_discovered");
                rel.put("description", clip("同一录音中已确认的说话人：" + label + " " + entityLabel + "，" + otherLabel + " "
                        + p.get("entity_label")));
                relations.add(rel);
                target = Map.of("ref", ref);
            } else {
                target = Map.of("id", existing.get(0));
            }
            Lines theirs = lines(assetId, otherLabel);
            Map<String, Object> rev = new LinkedHashMap<>();
            rev.put("relation", target);
            rev.put("asset_id", assetId);
            rev.put("segment_id", mine.firstSegment() != null ? mine.firstSegment() : theirs.firstSegment());
            rev.put("source_family", family);
            rev.put("kind", "speaker");
            rev.put("snippet", clip("[" + label + " → " + entityLabel + "] " + firstLine(mine.text()) + " / [" + otherLabel + " → "
                    + p.get("entity_label") + "] " + firstLine(theirs.text())));
            evidence.add(rev);
            partners.add((String) p.get("id"));
        }
        Map<String, Object> change = new LinkedHashMap<>();
        change.put("reason", clip("说话人身份确认：" + assetId + " " + label + " → " + entityLabel + "（" + reason.strip() + "）（" + actor + "）"));
        change.put("relations", relations);
        change.put("evidence", evidence);
        Map<String, Object> out = graph.changes(change);
        @SuppressWarnings("unchecked")
        List<String> evIds = (List<String>) out.get("evidence_ids");
        jdbc.update("UPDATE da_speaker_identity SET evidence_ids = ?::text[] WHERE id = ?", Sql.array(evIds), id);
        // 关系证据也记到对方的确认上：撤销任何一方都会作废它
        for (int i = 0; i < partners.size(); i++) {
            jdbc.update("UPDATE da_speaker_identity SET evidence_ids = array_append(evidence_ids, ?::text) WHERE id = ?",
                    evIds.get(i + 1), partners.get(i));
        }
        Map<String, Object> result = identityById(id);
        result.put("graph", Map.of("evidence_ids", evIds, "relations", out.get("relations")));
        return result;
    }

    /**
     * {@code POST /assets/{id}/speakers/{label}/identity:revoke}：撤销有效的确认（保留记录），并作废确认时写入图谱的证据
     * （证据不删除）。因此失去全部有效证据、仍是候选层的通联关系改为“已撤销”。
     */
    @Transactional
    public Map<String, Object> revokeSpeaker(String assetId, String label, Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        ownAsset(ctx, assetId);
        String reason = str(in, "reason");
        String actor = str(in, "actor_id");
        if (reason == null || reason.isBlank() || reason.length() > 500) {
            throw bad("reason");
        }
        if (actor == null || actor.length() > 40) {
            throw bad("actor_id");
        }
        List<Map<String, Object>> rows = jdbc.query(
                "SELECT id, evidence_ids, entity_label FROM da_speaker_identity WHERE asset_id = ? AND label = ? AND status = 'ACTIVE' FOR UPDATE",
                (rs, i) -> Map.<String, Object>of("id", rs.getString(1), "evidence_ids", Sql.strings(rs, "evidence_ids"),
                        "entity_label", rs.getString(3)), assetId, label);
        if (rows.isEmpty()) {
            throw new BasiraException(DataErrors.OBJECT_NOT_FOUND);
        }
        String identityId = (String) rows.get(0).get("id");
        Instant now = clock.instant();
        jdbc.update("UPDATE da_speaker_identity SET status = 'REVOKED', revoked_by = ?, revoked_at = ?, revoke_reason = ? WHERE id = ?",
                actor, Sql.ts(now), reason.strip(), identityId);
        @SuppressWarnings("unchecked")
        List<String> evIds = (List<String>) rows.get(0).get("evidence_ids");
        String why = clip("说话人身份确认已撤销：" + assetId + " " + label + " → " + rows.get(0).get("entity_label") + "（" + reason.strip()
                + "）（" + actor + "）");
        List<String> voided = evIds.isEmpty() ? List.of() : jdbc.query("""
                UPDATE gr_evidence SET voided_at = ?, voided_by = ?, void_reason = ?
                WHERE id = ANY (?) AND voided_at IS NULL RETURNING id""", (rs, i) -> rs.getString(1),
                Sql.ts(now), actor, why, Sql.array(evIds));
        if (!voided.isEmpty()) {
            List<Map<String, Object>> changed = new ArrayList<>();
            List<Map<String, Object>> revoke = new ArrayList<>();
            for (Map<String, Object> o : jdbc.query("""
                    SELECT DISTINCT e.entity_id, e.relation_id FROM gr_evidence e WHERE e.id = ANY (?)""",
                    (rs, i) -> {
                        Map<String, Object> m = new HashMap<>();
                        m.put("entity_id", rs.getString(1));
                        m.put("relation_id", rs.getString(2));
                        return m;
                    }, (Object) Sql.array(voided))) {
                if (o.get("entity_id") != null) {
                    Map<String, Object> e = graphRows.entity((String) o.get("entity_id"), false);
                    if (e != null) {
                        changed.add(com.basira.data.graph.GraphRows.ref("entity", e));
                    }
                    continue;
                }
                Map<String, Object> r = graphRows.relation((String) o.get("relation_id"), false);
                if (r == null) {
                    continue;
                }
                Integer left = jdbc.queryForObject("SELECT count(*) FROM gr_evidence WHERE relation_id = ? AND voided_at IS NULL",
                        Integer.class, r.get("id"));
                if ((left == null || left == 0) && "CANDIDATE".equals(r.get("tier")) && "system_discovered".equals(r.get("state"))) {
                    revoke.add(Map.of("id", r.get("id"), "expected_version", r.get("version"), "state", "revoked"));
                } else {
                    changed.add(com.basira.data.graph.GraphRows.ref("relation", r));
                }
            }
            if (!revoke.isEmpty()) {
                graph.changes(Map.of("reason", why, "relations", revoke));
            }
            graphRows.graphChanged(changed, voided, why);
        }
        Map<String, Object> result = identityById(identityId);
        result.put("voided_evidence_ids", voided);
        return result;
    }

    /** 当前结果中每个说话人标签的候选。 */
    private Map<String, Object> currentCandidates(String assetId) {
        Map<String, Object> out = new HashMap<>();
        jdbc.query("SELECT label, candidates FROM da_speaker WHERE asset_id = ? AND superseded_by IS NULL", rs -> {
            out.put(rs.getString(1), Sql.parse(rs.getString(2)));
        }, assetId);
        return out;
    }

    private record Lines(String firstSegment, String text) {
    }

    /** 当前结果中某个说话人的发言（按顺序拼接）。 */
    private Lines lines(String assetId, String label) {
        List<String[]> rows = jdbc.query("""
                SELECT id, text FROM da_segment WHERE asset_id = ? AND speaker_label = ? AND superseded_by IS NULL ORDER BY seq""",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, assetId, label);
        StringBuilder sb = new StringBuilder();
        for (String[] r : rows) {
            if (r[1] == null || r[1].isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(" / ");
            }
            sb.append(r[1].strip());
            if (sb.length() > SNIPPET_MAX) {
                break;
            }
        }
        return new Lines(rows.isEmpty() ? null : rows.get(0)[0], sb.toString());
    }

    private static String firstLine(String text) {
        int i = text.indexOf(" / ");
        return i < 0 ? text : text.substring(0, i);
    }

    private static String clip(String s) {
        return s.length() > SNIPPET_MAX ? s.substring(0, SNIPPET_MAX - 1) + "…" : s;
    }

    /** 本体是否允许这两个实体之间的通联关系。 */
    private boolean relationAllowed(String type, String otherId) {
        List<String> other = jdbc.query("SELECT type FROM gr_entity WHERE id = ? AND state NOT IN ('merged', 'denied')",
                (rs, i) -> rs.getString(1), otherId);
        if (other.isEmpty()) {
            return false;
        }
        try {
            ontology.current().relation(SPEAKER_RELATION, type, other.get(0));
            return true;
        } catch (BasiraException e) {
            return false;
        }
    }

    private Map<String, Object> identityById(String id) {
        return jdbc.query("SELECT * FROM da_speaker_identity WHERE id = ?", (rs, i) -> identity(rs), id).get(0);
    }

    /** 本组织的素材（看不到或不属于本组织都按不存在处理）。 */
    private void ownAsset(BasiraContext ctx, String assetId) {
        List<String> owner = jdbc.query("SELECT org_id FROM da_asset WHERE id = ?", (rs, i) -> rs.getString(1), assetId);
        if (owner.isEmpty() || !owner.get(0).equals(ctx.orgId())) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> mentions(String assetId, boolean all) {
        visible(assetId);
        return jdbc.query("SELECT * FROM da_mention WHERE asset_id = ?" + (all ? "" : " AND superseded_by IS NULL")
                + " ORDER BY id", (rs, i) -> mention(rs), assetId);
    }

    /** 提及的别名（doc/实体手工合并设计.md 第 9 节）：最多 3 个，每个 1–200 字，去重；格式不对按参数错误处理。 */
    static List<String> mentionAliases(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> l) || l.size() > 3) {
            throw bad("mentions.aliases");
        }
        List<String> out = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof String s) || s.isBlank() || s.strip().length() > 200) {
                throw bad("mentions.aliases");
            }
            if (!out.contains(s.strip())) {
                out.add(s.strip());
            }
        }
        return out;
    }

    /**
     * 提及上的属性（模型抽取，评审 R5-P04）：只收文本或数字，最多 10 个，值最长 200 字；是否符合本体由融合写入图谱时检查。
     */
    static Map<String, Object> mentionProperties(Object raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (out.size() >= 10 || !(e.getKey() instanceof String k) || k.isBlank() || k.length() > 64) {
                    continue;
                }
                Object v = e.getValue();
                if (v instanceof Number) {
                    out.put(k, v);
                } else if (v instanceof String s && !s.isBlank() && s.strip().length() <= 200) {
                    out.put(k, s.strip());
                }
            }
        }
        return out;
    }

    static Map<String, Object> mention(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("asset_id", rs.getString("asset_id"));
        m.put("task_id", rs.getString("task_id"));
        m.put("segment_id", rs.getString("segment_id"));
        m.put("text", rs.getString("text"));
        m.put("entity_type", rs.getString("entity_type"));
        m.put("identifiers", Sql.map(rs, "identifiers"));
        m.put("properties", Sql.map(rs, "properties"));
        m.put("aliases", Sql.strings(rs, "aliases"));
        m.put("match_keys", Sql.strings(rs, "match_keys"));
        m.put("char_start", Sql.integer(rs, "char_start"));
        m.put("char_end", Sql.integer(rs, "char_end"));
        m.put("confidence", Sql.dbl(rs, "confidence"));
        m.put("model_version", rs.getString("model_version"));
        m.put("superseded_by", rs.getString("superseded_by"));
        return m;
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> assertions(String assetId, boolean all) {
        visible(assetId);
        return jdbc.query("SELECT * FROM da_assertion WHERE asset_id = ?" + (all ? "" : " AND superseded_by IS NULL")
                + " ORDER BY id", (rs, i) -> assertion(rs), assetId);
    }

    private static final java.util.regex.Pattern METHOD_TAG = java.util.regex.Pattern.compile("[a-z][a-z0-9_]{1,47}");

    /** 手法标签：编码格式合法的前 5 个（是否在本体词表中由模型服务核对）。 */
    public static List<String> methodTags(Object raw) {
        List<String> out = new java.util.ArrayList<>();
        if (raw instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof String s && METHOD_TAG.matcher(s).matches() && !out.contains(s) && out.size() < 5) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    static Map<String, Object> assertion(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("asset_id", rs.getString("asset_id"));
        m.put("task_id", rs.getString("task_id"));
        m.put("segment_id", rs.getString("segment_id"));
        m.put("subject_mention_id", rs.getString("subject_mention_id"));
        m.put("object_mention_id", rs.getString("object_mention_id"));
        m.put("relation_type", rs.getString("relation_type"));
        m.put("method_tags", Sql.strings(rs, "method_tags"));
        m.put("snippet", rs.getString("snippet"));
        m.put("snippet_translated", rs.getString("snippet_translated"));
        m.put("snippet_verified", rs.getObject("snippet_verified"));
        m.put("snippet_start", rs.getObject("snippet_start"));
        m.put("snippet_end", rs.getObject("snippet_end"));
        m.put("confidence", Sql.dbl(rs, "confidence"));
        m.put("model_version", rs.getString("model_version"));
        m.put("superseded_by", rs.getString("superseded_by"));
        return m;
    }

    private void visible(String assetId) {
        Guard.dataOrg();
        Integer n = jdbc.queryForObject("SELECT count(*) FROM da_asset WHERE id = ?", Integer.class, assetId);
        if (n == null || n == 0) {
            throw new BasiraException(DataErrors.ASSET_NOT_FOUND);
        }
    }

    private static String segment(Map<Integer, String> segIds, Object seq) {
        if (seq == null) {
            return null;
        }
        String id = segIds.get(intOf(seq));
        if (id == null) {
            throw bad("segment_seq");
        }
        return id;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Map<String, Object> in, String key) {
        Object v = in.get(key);
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> l) || l.stream().anyMatch(x -> !(x instanceof Map))) {
            throw bad(key);
        }
        return (List<Map<String, Object>>) v;
    }

    private static BasiraException bad(String field) {
        return new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", field));
    }

    private static final Pattern STEP_TEXT = Pattern.compile("[^\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]{1,128}");

    /**
     * 处理记录：{@code {"steps": [{step, capability, provider, model, network}]}}，network 为 INTERNAL / EXTERNAL。
     * {@code external}（是否有步骤经外部模型处理）在这里根据步骤计算，不采信调用方。
     */
    static Map<String, Object> processing(Object raw) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof Map<?, ?> m) || !(m.get("steps") instanceof List<?> steps) || steps.size() > 64) {
            throw bad("processing");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        boolean external = false;
        for (Object o : steps) {
            if (!(o instanceof Map<?, ?> st)) {
                throw bad("processing.steps");
            }
            Map<String, Object> v = new LinkedHashMap<>();
            for (String k : List.of("step", "capability", "provider", "model")) {
                Object x = st.get(k);
                if (x != null && !(x instanceof String str && STEP_TEXT.matcher(str).matches())) {
                    throw bad("processing.steps." + k);
                }
                v.put(k, x);
            }
            Object net = st.get("network");
            if (!"INTERNAL".equals(net) && !"EXTERNAL".equals(net)) {
                throw bad("processing.steps.network");
            }
            v.put("network", net);
            external |= "EXTERNAL".equals(net);
            out.add(v);
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("external", external);
        r.put("steps", out);
        return r;
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null || v.toString().isBlank() ? null : v.toString();
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static Integer intOf(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    private static Long longOf(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    private static Float floatOf(Object v) {
        return v instanceof Number n ? n.floatValue() : null;
    }

    private static final java.util.regex.Pattern LANG = java.util.regex.Pattern.compile("[a-z]{2,3}(-[A-Za-z0-9]{2,4})?");

    /**
     * 段落的多语言译文：{@code translations} 为 {语言: 译文}，最多 8 种语言；没有时用主译文
     * （translation / translation_lang）组成。都没有时为 null。
     */
    static Object translations(Map<String, Object> s) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (s.get("translations") instanceof Map<?, ?> m) {
            if (m.size() > 8) {
                throw bad("segments.translations");
            }
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!(e.getKey() instanceof String k) || !LANG.matcher(k).matches() || !(e.getValue() instanceof String v)
                        || v.length() > 100_000) {
                    throw bad("segments.translations");
                }
                if (!v.isBlank()) {
                    out.put(k, v);
                }
            }
        } else if (s.get("translations") != null) {
            throw bad("segments.translations");
        }
        if (out.isEmpty() && s.get("translation") instanceof String t && !t.isBlank() && s.get("translation_lang") instanceof String l
                && LANG.matcher(l).matches()) {
            out.put(l, t);
        }
        return out.isEmpty() ? null : Sql.jsonb(out);
    }
}
