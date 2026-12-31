package com.basira.data.graph;

import static com.basira.data.graph.GraphService.bad;
import static com.basira.data.graph.GraphService.intOrNull;
import static com.basira.data.graph.GraphService.requireText;
import static com.basira.data.graph.GraphService.text;
import static com.basira.data.graph.GraphService.time;

import com.basira.data.domain.DataErrors;
import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 研判结论（候选状态）。依据对象及其当时的版本记录在 {@code basis}；读取时对比当前版本，变化的对象列在
 * {@code basis_changed}。进入 verified 只能经 {@code /graph/promote}（带审批单号）。
 */
public class AssessmentService {

    private static final Set<String> STATES = Set.of("pending_confirmation", "analyst_confirmed", "denied", "expired",
            "revoked", "superseded");
    private static final Set<String> AFTER_VERIFIED = Set.of("expired", "revoked", "superseded");
    private static final int MAX_BASIS = 200;

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AssessmentService.class);

    private final JdbcTemplate jdbc;
    private final GraphRows rows;
    private final Clock clock;
    private final com.basira.data.support.OrgScope orgScope;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public AssessmentService(JdbcTemplate jdbc, GraphRows rows, Clock clock, com.basira.data.support.OrgScope orgScope,
                             org.springframework.transaction.support.TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.rows = rows;
        this.clock = clock;
        this.orgScope = orgScope;
        this.tx = tx;
    }

    // ---------------------------------------------------------------- 到期

    /**
     * 到期处理（定时任务）：到期前 {@code remindAhead} 提醒作者一次（{@code data.assessment.expiring}），到期后状态改为
     * {@code expired}（{@code data.assessment.expired}）。已核实的结论同样到期。每条结论在所属组织下单独处理，一条失败不影响其他。
     *
     * @return 本次提醒和标记过期的条数
     */
    public int[] sweepExpiry(java.time.Duration remindAhead) {
        Instant now = clock.instant();
        int reminded = 0;
        int expired = 0;
        for (String[] d : due("expiring", now, now.plus(remindAhead))) {
            try {
                if (Boolean.TRUE.equals(orgScope.call(d[1], () -> tx.execute(s -> remind(d[0], now))))) {
                    reminded++;
                }
            } catch (RuntimeException e) {
                log.warn("Cannot send expiry reminder for assessment {}: {}", d[0], e.toString());
            }
        }
        for (String[] d : due("expired", now, now)) {
            try {
                if (Boolean.TRUE.equals(orgScope.call(d[1], () -> tx.execute(s -> expire(d[0], now))))) {
                    expired++;
                }
            } catch (RuntimeException e) {
                log.warn("Cannot expire assessment {}: {}", d[0], e.toString());
            }
        }
        return new int[] {reminded, expired};
    }

    private List<String[]> due(String kind, Instant now, Instant remindBefore) {
        return jdbc.query("SELECT id, org_id FROM da_assessments_due(?, ?, ?, 500)",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, kind, Sql.ts(now), Sql.ts(remindBefore));
    }

    private Boolean remind(String id, Instant now) {
        List<Map<String, Object>> hit = jdbc.queryForList("""
                UPDATE gr_assessment SET expiry_notified_at = ? WHERE id = ? AND expiry_notified_at IS NULL
                  AND state IN ('pending_confirmation', 'analyst_confirmed', 'verified') AND valid_until > ?
                RETURNING id, title, created_by, valid_until, state""", Sql.ts(now), id, Sql.ts(now));
        if (hit.isEmpty()) {
            return false;
        }
        rows.publish(id, "data.assessment.expiring", expiryEvent(hit.get(0)));
        return true;
    }

    private Boolean expire(String id, Instant now) {
        Map<String, Object> before = rows.assessment(id, true);
        if (before == null || !Set.of("pending_confirmation", "analyst_confirmed", "verified").contains(before.get("state"))
                || before.get("valid_until") == null || time(before.get("valid_until")).isAfter(now)) {
            return false;
        }
        jdbc.update("UPDATE gr_assessment SET state = 'expired', version = version + 1, updated_at = ? WHERE id = ?",
                Sql.ts(now), id);
        Map<String, Object> after = rows.assessment(id, false);
        String reason = "valid_until reached";
        rows.version("assessment", before, after, reason, null);
        rows.graphChanged(List.of(GraphRows.ref("assessment", after)), List.of(), reason);
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("id", id);
        ev.put("title", before.get("title"));
        ev.put("created_by", before.get("created_by"));
        ev.put("valid_until", before.get("valid_until"));
        ev.put("state", before.get("state"));
        rows.publish(id, "data.assessment.expired", expiryEvent(ev));
        return true;
    }

    private static Map<String, Object> expiryEvent(Map<String, Object> a) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assessment_id", a.get("id"));
        data.put("title", a.get("title"));
        data.put("author_id", a.get("created_by"));
        data.put("valid_until", String.valueOf(a.get("valid_until") instanceof java.sql.Timestamp t ? t.toInstant() : a.get("valid_until")));
        data.put("previous_state", a.get("state"));
        return data;
    }

    @Transactional
    public Map<String, Object> create(Map<String, Object> in) {
        BasiraContext ctx = requireOrg();
        String reason = requireText(in, "reason", 500);
        String state = in.get("state") == null ? "pending_confirmation" : in.get("state").toString();
        if (!Set.of("pending_confirmation", "analyst_confirmed").contains(state)) {
            throw bad("state");
        }
        List<Map<String, Object>> basis = snapshotBasis(rows, basisInput(in.get("basis")));
        Integer rating = rating(in.get("analyst_rating"));
        Structured st = Structured.of(in, null);
        Instant now = clock.instant();
        String id = Ids.next("ASM");
        jdbc.update("""
                INSERT INTO gr_assessment (id, org_id, title, statement, state, basis, analyst_rating, valid_until, version,
                  created_by, created_at, updated_at, likelihood, confidence, confidence_rationale, alternatives, gaps)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?, ?, ?, ?, ?, ?, ?)""",
                id, ctx.orgId(), requireText(in, "title", 500), requireText(in, "statement", 20_000), state,
                Sql.jsonb(basis), rating, Sql.ts(time(in.get("valid_until"))), author(ctx, in), Sql.ts(now), Sql.ts(now),
                st.likelihood(), st.confidence(), st.rationale(), Sql.jsonb(st.alternatives()), Sql.jsonb(st.gaps()));
        Map<String, Object> after = rows.assessment(id, false);
        rows.version("assessment", null, after, reason, null);
        rows.graphChanged(List.of(GraphRows.ref("assessment", after)), List.of(), reason);
        return Map.of("id", id, "version", after.get("version"));
    }

    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> in) {
        BasiraContext ctx = requireOrg();
        String reason = requireText(in, "reason", 500);
        Map<String, Object> before = rows.assessment(id, true);
        if (before == null || !ctx.orgId().equals(before.get("org_id"))) {
            throw new BasiraException(DataErrors.ASSESSMENT_NOT_FOUND);
        }
        Integer expected = intOrNull(in.get("expected_version"));
        if (expected == null || !Objects.equals(expected, before.get("version"))) {
            throw new BasiraException(DataErrors.VERSION_CONFLICT, Map.of("id", id, "current_version", before.get("version")));
        }
        boolean verified = "verified".equals(before.get("state"));
        if (verified) {
            // 已核实的结论只能失效（过期、撤销、被取代），内容不能再改
            if (in.keySet().stream().anyMatch(k -> CONTENT_FIELDS.contains(k))
                    || !in.containsKey("state") || !AFTER_VERIFIED.contains(String.valueOf(in.get("state")))) {
                throw new BasiraException(DataErrors.OBJECT_STATE, Msg.of("data.assessment.verified"));
            }
        }
        String state = in.containsKey("state") ? String.valueOf(in.get("state")) : (String) before.get("state");
        if (!verified && !STATES.contains(state)) {
            throw bad("state");
        }
        String supersededBy = text(in.containsKey("superseded_by") ? in.get("superseded_by") : before.get("superseded_by"), 40);
        if ("superseded".equals(state) && supersededBy == null) {
            throw bad("superseded_by");
        }
        List<Map<String, Object>> basis = in.containsKey("basis") ? snapshotBasis(rows, basisInput(in.get("basis")))
                : castList(before.get("basis"));
        Structured st = Structured.of(in, before);
        jdbc.update("""
                UPDATE gr_assessment SET title = ?, statement = ?, state = ?, basis = ?, analyst_rating = ?, valid_until = ?,
                  superseded_by = ?, likelihood = ?, confidence = ?, confidence_rationale = ?, alternatives = ?, gaps = ?,
                  version = version + 1, updated_at = ? WHERE id = ?""",
                in.containsKey("title") ? requireText(in, "title", 500) : before.get("title"),
                in.containsKey("statement") ? requireText(in, "statement", 20_000) : before.get("statement"),
                state, Sql.jsonb(basis),
                in.containsKey("analyst_rating") ? rating(in.get("analyst_rating")) : before.get("analyst_rating"),
                Sql.ts(time(in.containsKey("valid_until") ? in.get("valid_until") : before.get("valid_until"))),
                supersededBy, st.likelihood(), st.confidence(), st.rationale(), Sql.jsonb(st.alternatives()),
                Sql.jsonb(st.gaps()), Sql.ts(clock.instant()), id);
        Map<String, Object> after = rows.assessment(id, false);
        rows.version("assessment", before, after, reason, text(in.get("approval_id"), 40));
        rows.graphChanged(List.of(GraphRows.ref("assessment", after)), List.of(), reason);
        return Map.of("id", id, "version", after.get("version"));
    }

    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String q) {
        return list(q, null, null);
    }

    /** {@code confidence=unknown} 查未填置信度的结论。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> list(String q, String likelihood, String confidence) {
        Guard.dataOrg();
        if (likelihood != null && !LIKELIHOODS.contains(likelihood)) {
            throw bad("likelihood");
        }
        if (confidence != null && !CONFIDENCES.contains(confidence) && !"unknown".equals(confidence)) {
            throw bad("confidence");
        }
        return rows.assessments(q, likelihood, confidence, 50);
    }

    @Transactional(readOnly = true)
    public Map<String, Object> get(String id) {
        Guard.dataOrg();
        Map<String, Object> a = rows.assessment(id, false);
        if (a == null) {
            throw new BasiraException(DataErrors.ASSESSMENT_NOT_FOUND);
        }
        List<Map<String, Object>> changed = compare(a.get("basis"));
        Map<String, Object> out = new LinkedHashMap<>(a);
        out.put("basis_changed", changed);
        out.put("basis_shaken", changed.stream().anyMatch(c -> "shaken".equals(c.get("kind"))));
        return out;
    }

    /**
     * 对比依据快照与当前状态（评审 Z33）。版本或指纹变化的对象列出，并分级：
     * {@code shaken}（动摇：对象不见了、被否决或撤销、从可信层降下、原有证据所在的素材不再支持它）、
     * {@code updated}（有更新：只是改了描述、强度、追加了新的证据等）。旧快照没有指纹时只比较版本。
     */
    List<Map<String, Object>> compare(Object basis) {
        List<Map<String, Object>> changed = new ArrayList<>();
        for (Object o : (List<?>) basis) {
            Map<?, ?> ref = (Map<?, ?>) o;
            String type = String.valueOf(ref.get("type"));
            Map<String, Object> cur = rows.fingerprint(type, String.valueOf(ref.get("id")));
            Object recorded = ref.get("version");
            boolean versionChanged = cur == null || !Objects.equals(((Number) recorded).intValue(), cur.get("version"));
            boolean fpChanged = cur != null && ref.get("fp") != null && !ref.get("fp").equals(cur.get("fp"));
            if (!versionChanged && !fpChanged) {
                continue;
            }
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("type", type);
            c.put("id", ref.get("id"));
            c.put("recorded_version", recorded);
            c.put("current_version", cur == null ? null : cur.get("version"));
            List<String> lost = new ArrayList<>();
            List<String> added = new ArrayList<>();
            boolean shaken = cur == null || SHAKEN_STATES.contains(String.valueOf(cur.get("state")));
            if (cur != null && ref.get("fp") != null) {
                List<?> before = (List<?>) ref.get("assets");
                List<?> now = (List<?>) cur.get("assets");
                before.stream().filter(x -> !now.contains(x)).forEach(x -> lost.add(String.valueOf(x)));
                now.stream().filter(x -> !before.contains(x)).forEach(x -> added.add(String.valueOf(x)));
                shaken = shaken || !lost.isEmpty() || ("TRUSTED".equals(ref.get("tier")) && !"TRUSTED".equals(cur.get("tier")))
                        || !Objects.equals(ref.get("state"), cur.get("state")) && SHAKEN_STATES.contains(String.valueOf(cur.get("state")));
                c.put("recorded_state", ref.get("state"));
                c.put("current_state", cur.get("state"));
            }
            c.put("lost_assets", lost);
            c.put("new_assets", added);
            c.put("kind", shaken ? "shaken" : "updated");
            c.put("fp_only", !versionChanged);
            changed.add(c);
        }
        return changed;
    }

    private static final Set<String> SHAKEN_STATES = Set.of("denied", "revoked", "expired", "merged");

    /**
     * 依据巡检（评审 Z33、Z34）：版本变化由写入时的事件通知；追加、作废证据不改版本，由这里按指纹发现。
     * 只报告“版本没变、指纹变了”的对象；最近 {@code grace} 内有证据作废的结论下一轮再查（重新处理后新结果的融合会补回证据）。
     * 同一组变化只通知一次。
     */
    public int sweepBasis(java.time.Duration grace) {
        int alerted = 0;
        String after = null;
        Instant voidCut = clock.instant().minus(grace);
        while (true) {
            List<String[]> page = jdbc.query("SELECT id, org_id FROM da_assessments_active(?, 200)",
                    (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, after);
            for (String[] a : page) {
                try {
                    if (Boolean.TRUE.equals(orgScope.call(a[1], () -> tx.execute(st -> checkBasis(a[0], voidCut))))) {
                        alerted++;
                    }
                } catch (RuntimeException e) {
                    log.warn("Cannot check basis of assessment {}: {}", a[0], e.toString());
                }
            }
            if (page.size() < 200) {
                return alerted;
            }
            after = page.get(page.size() - 1)[0];
        }
    }

    private Boolean checkBasis(String id, Instant voidCut) {
        Map<String, Object> a = rows.assessment(id, true);
        if (a == null) {
            return false;
        }
        for (Object o : (List<?>) a.get("basis")) {
            Map<?, ?> ref = (Map<?, ?>) o;
            String col = "relation".equals(ref.get("type")) ? "relation_id" : "entity_id";
            Boolean recent = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM gr_evidence WHERE " + col + " = ? AND voided_at >= ?)",
                    Boolean.class, ref.get("id"), Sql.ts(voidCut));
            if (Boolean.TRUE.equals(recent)) {
                return false;
            }
        }
        List<Map<String, Object>> fpOnly = compare(a.get("basis")).stream().filter(c -> Boolean.TRUE.equals(c.get("fp_only"))).toList();
        if (fpOnly.isEmpty()) {
            return false;
        }
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> c : fpOnly) {
            Map<String, Object> f = rows.fingerprint((String) c.get("type"), String.valueOf(c.get("id")));
            sb.append(c.get("id")).append(':').append(f == null ? "-" : f.get("fp")).append(';');
        }
        String key = GraphRows.sha256(sb.toString());
        if (key.equals(jdbc.queryForObject("SELECT basis_alert_fp FROM gr_assessment WHERE id = ?", String.class, id))) {
            return false;
        }
        jdbc.update("UPDATE gr_assessment SET basis_alert_fp = ? WHERE id = ?", key, id);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("assessment_id", id);
        data.put("title", a.get("title"));
        data.put("author_id", a.get("created_by"));
        List<Map<String, Object>> objs = new ArrayList<>();
        for (Map<String, Object> c : fpOnly) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("object_type", c.get("type"));
            m.put("object_id", c.get("id"));
            m.put("version", c.get("current_version"));
            m.put("kind", c.get("kind"));
            m.put("lost_assets", c.get("lost_assets"));
            m.put("new_assets", c.get("new_assets"));
            objs.add(m);
        }
        data.put("changed_objects", objs);
        data.put("shaken", fpOnly.stream().anyMatch(c -> "shaken".equals(c.get("kind"))));
        rows.publish(id, "data.assessment.basis-changed", data);
        return true;
    }

    /**
     * {@code POST /assessments/{id}/rebaseline}：作者复核依据后，把依据快照更新为当前状态（评审 Z33：“已复核”要留痕）。
     * 已核实的结论内容不能改，但可以复核依据；记一个新版本，原因写入版本记录。
     */
    @Transactional
    public Map<String, Object> rebaseline(String id, Map<String, Object> in) {
        BasiraContext ctx = requireOrg();
        String reason = requireText(in, "reason", 500);
        Map<String, Object> before = rows.assessment(id, true);
        if (before == null || !ctx.orgId().equals(before.get("org_id"))) {
            throw new BasiraException(DataErrors.ASSESSMENT_NOT_FOUND);
        }
        List<Map<String, Object>> changed = compare(before.get("basis"));
        List<Map<String, Object>> refs = new ArrayList<>();
        for (Object o : (List<?>) before.get("basis")) {
            Map<?, ?> ref = (Map<?, ?>) o;
            refs.add(Map.of("type", ref.get("type"), "id", ref.get("id")));
        }
        List<Map<String, Object>> basis = snapshotBasis(rows, refs);
        jdbc.update("UPDATE gr_assessment SET basis = ?, basis_alert_fp = NULL, version = version + 1, updated_at = ? WHERE id = ?",
                Sql.jsonb(basis), Sql.ts(clock.instant()), id);
        Map<String, Object> after = rows.assessment(id, false);
        rows.version("assessment", before, after, "复核依据：" + reason, null);
        return Map.of("id", id, "version", after.get("version"), "reviewed_changes", changed);
    }

    private GraphService graph;

    public void setGraph(GraphService graph) {
        this.graph = graph;
    }

    /**
     * 撤销证据全部作废的系统发现候选关系（评审 Z34）：作废超过宽限期仍没有补回证据的，在所属组织下撤销（产生图谱变化，
     * 业务服务据此重新印证、依据巡检据此通知结论作者）。人工确认、可信层的关系和公共图谱的关系不自动撤销。
     */
    public int sweepOrphans(java.time.Duration grace) {
        List<String[]> orphans = jdbc.query("SELECT id, org_id FROM da_orphan_relations(?, 200)",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, Sql.ts(clock.instant().minus(grace)));
        int n = 0;
        for (String[] o : orphans) {
            try {
                orgScope.callWith(o[1], Set.of("data.public:write"), () -> tx.execute(st -> {
                    Map<String, Object> r = rows.relation(o[0], true);
                    if (r == null || !"system_discovered".equals(r.get("state")) || !"CANDIDATE".equals(r.get("tier"))) {
                        return null;
                    }
                    graph.changes(Map.of("reason", "证据已全部作废（重新处理或撤销确认后没有补回），自动撤销", "relations",
                            List.of(Map.of("id", o[0], "expected_version", r.get("version"), "state", "revoked"))));
                    return null;
                }));
                n++;
            } catch (RuntimeException e) {
                log.warn("Cannot revoke orphan relation {}: {}", o[0], e.toString());
            }
        }
        return n;
    }

    /** 依据：每个对象必须可见（本组织或 PUBLIC），记录当前版本。 */
    static List<Map<String, Object>> snapshotBasis(GraphRows rows, List<?> refs) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : refs) {
            if (!(o instanceof Map<?, ?> ref) || !Set.of("entity", "relation").contains(String.valueOf(ref.get("type")))
                    || ref.get("id") == null) {
                throw bad("basis");
            }
            Map<String, Object> cur = rows.object(ref.get("type").toString(), ref.get("id").toString(), false);
            if (cur == null) {
                throw GraphRows.notFound();
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", ref.get("type"));
            m.put("id", ref.get("id"));
            m.put("version", cur.get("version"));
            // 依据指纹（评审 Z33）：记下当时的状态、层级和有效证据所在的素材，之后据此判断“动摇”还是“有更新”
            Map<String, Object> fp = rows.fingerprint(ref.get("type").toString(), ref.get("id").toString());
            m.put("state", fp.get("state"));
            m.put("tier", fp.get("tier"));
            m.put("assets", fp.get("assets"));
            m.put("fp", fp.get("fp"));
            out.add(m);
        }
        return out;
    }

    private static List<?> basisInput(Object v) {
        if (!(v instanceof List<?> l) || l.isEmpty() || l.size() > MAX_BASIS) {
            throw bad("basis");
        }
        return l;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> castList(Object v) {
        return (List<Map<String, Object>>) v;
    }

    /** 已核实后不能再改的内容字段。 */
    static final Set<String> CONTENT_FIELDS = Set.of("title", "statement", "basis", "analyst_rating", "valid_until",
            "likelihood", "confidence", "confidence_rationale", "alternatives", "gaps");
    /** ICD 203 七级可能性（决策 4 方案 A 的默认值），存编码。 */
    static final List<String> LIKELIHOODS = List.of("almost_certain", "very_likely", "likely", "roughly_even", "unlikely",
            "very_unlikely", "almost_no_chance");
    static final List<String> CONFIDENCES = List.of("high", "medium", "low");

    /** 结构化字段（设计 11.2）：请求里没有的字段沿用 {@code before}（新建时为空）。 */
    record Structured(String likelihood, String confidence, String rationale, List<String> alternatives,
                      List<Map<String, String>> gaps) {

        static Structured of(Map<String, Object> in, Map<String, Object> before) {
            String likelihood = pick(in, before, "likelihood");
            if (likelihood != null && !LIKELIHOODS.contains(likelihood)) {
                throw bad("likelihood");
            }
            String confidence = pick(in, before, "confidence");
            if (confidence != null && !CONFIDENCES.contains(confidence)) {
                throw bad("confidence");
            }
            String rationale = text(in.containsKey("confidence_rationale") ? in.get("confidence_rationale")
                    : before == null ? null : before.get("confidence_rationale"), 2000);
            if (rationale != null && rationale.length() > 2000) {
                throw bad("confidence_rationale");
            }
            if (confidence != null && rationale == null) {
                // 填了置信度就要写明理由
                throw bad("confidence_rationale");
            }
            if (confidence == null) {
                rationale = null;
            }
            Object alt = in.containsKey("alternatives") ? in.get("alternatives") : before == null ? null : before.get("alternatives");
            List<String> alternatives = new ArrayList<>();
            if (alt != null) {
                if (!(alt instanceof List<?> l) || l.size() > 10) {
                    throw bad("alternatives");
                }
                for (Object o : l) {
                    String s = o instanceof String x ? x.strip() : null;
                    if (s == null || s.length() > 1000) {
                        throw bad("alternatives");
                    }
                    if (!s.isEmpty()) {
                        alternatives.add(s);
                    }
                }
            }
            Object g = in.containsKey("gaps") ? in.get("gaps") : before == null ? null : before.get("gaps");
            List<Map<String, String>> gaps = new ArrayList<>();
            if (g != null) {
                if (!(g instanceof List<?> l) || l.size() > 20) {
                    throw bad("gaps");
                }
                for (Object o : l) {
                    if (!(o instanceof Map<?, ?> m) || !(m.get("gap") instanceof String gap)) {
                        throw bad("gaps");
                    }
                    String sug = m.get("suggestion") == null ? "" : m.get("suggestion") instanceof String x ? x.strip() : null;
                    if (sug == null || gap.strip().length() > 1000 || sug.length() > 1000) {
                        throw bad("gaps");
                    }
                    if (!gap.isBlank()) {
                        Map<String, String> e = new LinkedHashMap<>();
                        e.put("gap", gap.strip());
                        e.put("suggestion", sug);
                        gaps.add(e);
                    }
                }
            }
            return new Structured(likelihood, confidence, rationale, alternatives, gaps);
        }

        private static String pick(Map<String, Object> in, Map<String, Object> before, String k) {
            Object v = in.containsKey(k) ? in.get(k) : before == null ? null : before.get(k);
            return v == null || v.toString().isBlank() ? null : v.toString();
        }
    }

    private static Integer rating(Object v) {
        Integer r = intOrNull(v);
        if (r != null && (r < 1 || r > 6)) {
            throw bad("analyst_rating");
        }
        return r;
    }

    /** 作者：业务服务以服务身份代分析员写入时，在请求中给出 {@code author_id}；用户本人调用时为本人。 */
    private static String author(BasiraContext ctx, Map<String, Object> in) {
        if (ctx.isService()) {
            return requireText(in, "author_id", 40);
        }
        return ctx.actorId();
    }

    private static BasiraContext requireOrg() {
        BasiraContext ctx = Guard.write();
        if (Guard.isPublic(ctx)) {
            throw new BasiraException(DataErrors.ORG_NOT_ALLOWED, Msg.of("data.assessment.public"));
        }
        return ctx;
    }
}
