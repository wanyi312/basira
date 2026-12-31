package com.basira.biz.report;

import com.basira.biz.alert.AlertService;
import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.client.DataClient;
import com.basira.biz.client.NtfClient;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.outbound.Outbound;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.crypto.Digests;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 报告（第 6 章）：模板、起草（乐观锁）、提交审批、签发（冻结快照 + PDF）、撤销、归档、跨组织交付审批。
 * 签发时在一个本地事务中保存快照和 PDF 并发出 {@code biz.report.published}；引用的候选对象经异步队列提升为可信。
 */
public class ReportService {

    public static final String EDIT = "biz.report:edit";
    public static final String SUBMIT = "biz.report:submit";
    public static final String REVOKE = "biz.report:revoke";
    public static final String CROSS_ORG = "biz.report:cross-org-submit";
    public static final String EXPORT = "biz.report:export";
    public static final String TEMPLATE_MANAGE = "biz.report-template:manage";
    public static final String PUBLISH_TYPE = "report_publish";
    public static final String CROSS_ORG_TYPE = "report_cross_org";
    private static final Set<String> REF_TYPES = Set.of("assessment", "entity", "relation", "alert", "evidence");
    private static final String TOPIC = "biz.events";

    private final JdbcTemplate jdbc;
    private final ApprovalEngine approvals;
    private final DataClient data;
    private final NtfClient ntf;
    private final AlertService alerts;
    private final EventPublisher events;
    private final Outbound outbound;
    private final PdfRenderer pdf;
    private final ObjectMapper json;
    private final Clock clock;

    private java.time.ZoneId reportZone = java.time.ZoneId.of("Asia/Shanghai");

    /** 报告文件中时间的显示时区（{@code biz.report-zone}）。 */
    private com.basira.biz.client.Directory directory;

    /** 跨组织交付校验目标组织和接收人（评审 Z30）。 */
    public void setDirectory(com.basira.biz.client.Directory directory) {
        this.directory = directory;
    }

    /** 跨组织交付的最长期限（评审 Z30）。 */
    public static final java.time.Duration CROSS_ORG_MAX = java.time.Duration.ofDays(90);

    public void setReportZone(java.time.ZoneId zone) {
        this.reportZone = zone;
    }

    /** 报告文件中的时间：本地时间到分钟，并写出 UTC 偏移，例如 {@code 2026-12-17 10:20 (UTC+08:00)}。 */
    public static String displayTime(Instant t, java.time.ZoneId zone) {
        java.time.ZonedDateTime z = t.atZone(zone).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
        String offset = z.getOffset().getTotalSeconds() == 0 ? "" : z.getOffset().getId();
        return z.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")) + " (UTC" + offset + ")";
    }

    public ReportService(JdbcTemplate jdbc, ApprovalEngine approvals, DataClient data, NtfClient ntf, AlertService alerts,
                         EventPublisher events, Outbound outbound, PdfRenderer pdf, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.data = data;
        this.ntf = ntf;
        this.alerts = alerts;
        this.events = events;
        this.outbound = outbound;
        this.pdf = pdf;
        this.json = json;
        this.clock = clock;
    }

    // ---------------------------------------------------------------- 模板

    public List<Map<String, Object>> templates() {
        return jdbc.query("SELECT * FROM biz_report_template ORDER BY org_id = 'PUBLIC', name", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("name"));
            m.put("platform_default", Orgs.PUBLIC.equals(rs.getString("org_id")));
            m.put("sections", Sql.list(rs, "sections"));
            m.put("version", rs.getInt("version"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            return m;
        });
    }

    @Transactional
    public Map<String, Object> saveTemplate(String id, Map<String, Object> body) {
        String name = Json.text(body, "name", 128, true);
        List<Map<String, Object>> sections = new ArrayList<>();
        Set<String> keys = new java.util.HashSet<>();
        for (Map<String, Object> s : Json.maps(body.get("sections"), "sections")) {
            String key = Json.text(s, "key", 48, true);
            if (!key.matches("[a-z][a-z0-9_]*") || !keys.add(key)) {
                throw Json.bad("sections");
            }
            sections.add(Map.of("key", key, "title", Json.text(s, "title", 128, true)));
        }
        if (sections.isEmpty() || sections.size() > 30) {
            throw Json.bad("sections");
        }
        if (id == null) {
            id = Ids.next("TPL");
            jdbc.update("INSERT INTO biz_report_template (id, org_id, name, sections, updated_at) VALUES (?, ?, ?, ?, ?)", id,
                    ContextHolder.require().orgId(), name, Sql.jsonb(sections), Sql.ts(clock.instant()));
        } else {
            int n = jdbc.update("""
                    UPDATE biz_report_template SET name = ?, sections = ?, updated_at = ?, version = version + 1
                    WHERE id = ? AND org_id = ? AND version = ?""", name, Sql.jsonb(sections), Sql.ts(clock.instant()), id,
                    ContextHolder.require().orgId(), Json.expectedVersion(body));
            if (n == 0) {
                throw new BasiraException(BizErrors.VERSION_CONFLICT);
            }
        }
        String fid = id;
        return templates().stream().filter(t -> fid.equals(t.get("id"))).findFirst().orElseThrow();
    }

    // ---------------------------------------------------------------- 起草

    @Transactional
    public Map<String, Object> create(Map<String, Object> body) {
        String templateId = Json.text(body, "template_id", 40, false);
        Map<String, Object> content = body.get("body") == null ? null : Json.map(body, "body", true);
        if (content == null) {
            content = fromTemplate(templateId == null ? "TPL-DEFAULT" : templateId);
        }
        validateBody(content);
        String id = Ids.next("RPT");
        Instant now = clock.instant();
        BasiraContext ctx = ContextHolder.require();
        jdbc.update("""
                INSERT INTO biz_report (id, org_id, template_id, title, classification, status, author_id, body, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'DRAFT', ?, ?, ?, ?)""", id, ctx.orgId(), templateId == null ? "TPL-DEFAULT" : templateId,
                Json.text(body, "title", 500, true), classification(body), ctx.actorId(), Sql.jsonb(content), Sql.ts(now), Sql.ts(now));
        return get(id);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> fromTemplate(String templateId) {
        List<Object> sections = jdbc.query("SELECT sections FROM biz_report_template WHERE id = ?", (rs, i) -> Sql.list(rs, "sections"),
                templateId).stream().findFirst().orElseThrow(() -> Json.bad("template_id"));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : sections) {
            Map<String, Object> s = new LinkedHashMap<>((Map<String, Object>) o);
            s.put("content", "");
            s.put("refs", List.of());
            out.add(s);
        }
        return Map.of("sections", out);
    }

    /** 报告密级只能取平台密级表中的值（评审 Z03、Z16）：自由文本会让后续按密级的判断失效。 */
    public static final List<String> CLASSIFICATIONS = List.of("UNCLASSIFIED", "INTERNAL", "CONFIDENTIAL", "SECRET");

    private static String classification(Map<String, Object> body) {
        String c = checkedClassification(body);
        return c == null ? "INTERNAL" : c;
    }

    private static String checkedClassification(Map<String, Object> body) {
        String c = Json.text(body, "classification", 16, false);
        if (c != null && !CLASSIFICATIONS.contains(c)) {
            throw Json.bad("classification");
        }
        return c;
    }

    /** 正文：{@code {"sections": [{"key", "title", "content", "refs": [{"type", "id", "version"}]}]}}。 */
    private static void validateBody(Map<String, Object> body) {
        List<Map<String, Object>> sections = Json.maps(body.get("sections"), "body");
        if (sections.isEmpty() || sections.size() > 30) {
            throw Json.bad("body");
        }
        int refs = 0;
        for (Map<String, Object> s : sections) {
            Json.text(s, "key", 48, true);
            Json.text(s, "title", 128, true);
            if (s.get("content") != null && !(s.get("content") instanceof String c && c.length() <= 100_000)) {
                throw Json.bad("body");
            }
            List<Map<String, Object>> drafts = Json.maps(s.get("ai_drafts"), "ai_drafts");
            if (drafts.size() > 20) {
                throw Json.bad("ai_drafts");
            }
            for (Map<String, Object> d : drafts) {
                Json.text(d, "text", 20_000, true);
                Json.maps(d.get("citations"), "ai_drafts.citations");
            }
            for (Map<String, Object> r : Json.maps(s.get("refs"), "refs")) {
                if (!REF_TYPES.contains(String.valueOf(r.get("type")))) {
                    throw Json.bad("refs");
                }
                Json.text(r, "id", 40, true);
                refs++;
            }
        }
        if (refs > 200) {
            throw Json.bad("refs");
        }
    }

    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> body) {
        Map<String, Object> r = lock(id);
        if (!"DRAFT".equals(r.get("status"))) {
            throw "IN_REVIEW".equals(r.get("status")) ? new BasiraException(BizErrors.LOCKED)
                    : new BasiraException(BizErrors.STATE, Msg.of("biz.report.state", r.get("status")));
        }
        Map<String, Object> content = Json.map(body, "body", true);
        validateBody(content);
        stampDrafts(content, parse(r.get("body").toString()));
        int n = jdbc.update("""
                UPDATE biz_report SET title = coalesce(?, title), classification = coalesce(?, classification), body = ?, updated_at = ?,
                  version = version + 1 WHERE id = ? AND version = ?""", Json.text(body, "title", 500, false),
                checkedClassification(body), Sql.jsonb(content), Sql.ts(clock.instant()), id, Json.expectedVersion(body));
        if (n == 0) {
            throw new BasiraException(BizErrors.VERSION_CONFLICT, Map.of("current_version", r.get("version")));
        }
        return get(id);
    }

    @Transactional
    public Map<String, Object> submit(String id, Map<String, Object> body) {
        Map<String, Object> r = lock(id);
        if (!"DRAFT".equals(r.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.state", r.get("status")));
        }
        int v = ((Number) r.get("version")).intValue();
        if (body.get("expected_version") != null && Json.expectedVersion(body) != v) {
            throw new BasiraException(BizErrors.VERSION_CONFLICT);
        }
        long pending = pendingDrafts(parse(r.get("body").toString()));
        if (pending > 0) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.ai-draft-pending", pending));
        }
        // 分发范围在提交时确定、随审批一起审（决策 10 方案 A）；提交时记下引用对象的版本，审批人据此看到“提交后有变化”的依据。
        // 不带分发范围的旧式提交：审批通过后仍由作者签发。
        Map<String, Object> payload = new LinkedHashMap<>();
        if (body.get("recipients") != null) {
            Map<String, Object> dist = new LinkedHashMap<>();
            dist.put("recipients", recipients(body.get("recipients"), ContextHolder.require().orgId()));
            dist.put("require_ack", Boolean.TRUE.equals(body.get("require_ack")));
            payload.put("distribution", dist);
        }
        payload.put("refs", submittedRefs(parse(r.get("body").toString())));
        Optional<String> ap = approvals.submit(new ApprovalEngine.Submission(PUBLISH_TYPE, id, v, "报告：" + r.get("title"), payload));
        jdbc.update("UPDATE biz_report SET status = ?, updated_at = ?, version = version + 1 WHERE id = ?",
                ap.isPresent() ? "IN_REVIEW" : "APPROVED", Sql.ts(clock.instant()), id);
        if (ap.isEmpty() && payload.get("distribution") instanceof Map<?, ?> dist) {
            // 本组织报告不需要审批：提交即签发
            @SuppressWarnings("unchecked")
            Map<String, Object> d = (Map<String, Object>) dist;
            return publish(id, d);
        }
        return get(id);
    }

    /** 提交时引用的对象及其当前版本。 */
    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> submittedRefs(Map<String, Object> content) {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> seen = new java.util.HashSet<>();
        for (Map<String, Object> s : (List<Map<String, Object>>) content.get("sections")) {
            for (Map<String, Object> ref : (List<Map<String, Object>>) s.getOrDefault("refs", List.of())) {
                String type = String.valueOf(ref.get("type"));
                String rid = String.valueOf(ref.get("id"));
                if (!seen.add(type + ":" + rid)) {
                    continue;
                }
                Map<String, Object> obj = current(type, rid);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("type", type);
                m.put("id", rid);
                m.put("version", obj == null ? ref.get("version") : obj.get("version"));
                out.add(m);
            }
        }
        return out;
    }

    /** 引用对象的当前内容；读不到（已删除或无权）时为 null。 */
    private Map<String, Object> current(String type, String rid) {
        try {
            return switch (type) {
                case "assessment" -> data.assessment(rid);
                case "entity" -> data.entity(rid);
                case "relation" -> data.relation(rid);
                case "alert" -> alerts.get(rid);
                default -> null;
            };
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 实体、关系的这些状态不能作为签发依据（评审 Z27）。 */
    private static final Set<String> DEAD_STATES = Set.of("denied", "merged", "retracted", "deleted");

    /**
     * 签发前的依据核查（评审 Z27）：引用对象已不存在、已被否决或合并，或者引用的结论不再是“已确认”、依据已动摇，
     * 就不能签发。只是版本变化（例如新增证据、印证强度变化）不阻止签发，只在审批页上标出。
     * @return 不能作为依据的对象及原因（空表示可以签发）
     */
    private List<Map<String, Object>> basisProblems(List<Map<String, Object>> refs) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> ref : refs) {
            String type = String.valueOf(ref.get("type"));
            if (!DRAFT_TYPES.contains(type)) {
                continue; // 告警等不作为事实依据
            }
            Map<String, Object> obj = current(type, String.valueOf(ref.get("id")));
            String reason = null;
            if (obj == null) {
                reason = "missing";
            } else if ("assessment".equals(type)) {
                if (Boolean.TRUE.equals(obj.get("basis_shaken"))) {
                    reason = "basis_shaken";
                } else if (!Set.of("analyst_confirmed", "verified").contains(String.valueOf(obj.get("state")))) {
                    reason = "state:" + obj.get("state");
                }
            } else if (DEAD_STATES.contains(String.valueOf(obj.get("state")))) {
                reason = "state:" + obj.get("state");
            }
            if (reason != null) {
                out.add(Map.of("type", type, "id", String.valueOf(ref.get("id")), "reason", reason));
            }
        }
        return out;
    }

    private void requireSoundBasis(List<Map<String, Object>> refs) {
        List<Map<String, Object>> bad = basisProblems(refs);
        if (!bad.isEmpty()) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.basis-invalid",
                    String.join("，", bad.stream().map(b -> b.get("id") + "（" + b.get("reason") + "）").toList())));
        }
    }

    /**
     * 审批人看到的报告（审批即知悉，决策 3、10）：提交的正文（审批期间锁定）、分发范围、引用对象及“提交后是否有变化”。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> approvalView(String id, Map<String, Object> payload) {
        Map<String, Object> r = jdbc.queryForList("SELECT id, title, classification, body::text AS body, status, author_id, version FROM biz_report WHERE id = ?", id)
                .stream().findFirst().orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
        Map<String, Object> content = parse(String.valueOf(r.get("body")));
        List<Map<String, Object>> sections = new ArrayList<>();
        for (Map<String, Object> s : (List<Map<String, Object>>) content.get("sections")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("title", s.get("title"));
            m.put("content", s.getOrDefault("content", ""));
            m.put("ai_drafts", ((List<Map<String, Object>>) s.getOrDefault("ai_drafts", List.of())).stream()
                    .filter(d -> "CONFIRMED".equals(d.get("status"))).map(d -> Map.of("text", d.getOrDefault("text", ""))).toList());
            sections.add(m);
        }
        List<Map<String, Object>> refs = new ArrayList<>();
        for (Map<String, Object> ref : (List<Map<String, Object>>) payload.getOrDefault("refs", List.of())) {
            Map<String, Object> obj = current(String.valueOf(ref.get("type")), String.valueOf(ref.get("id")));
            Map<String, Object> m = new LinkedHashMap<>(ref);
            m.put("label", obj == null ? null : obj.getOrDefault("label", obj.getOrDefault("title", obj.get("type"))));
            m.put("current_version", obj == null ? null : obj.get("version"));
            m.put("missing", obj == null);
            m.put("changed", obj != null && ref.get("version") != null && !String.valueOf(ref.get("version")).equals(String.valueOf(obj.get("version"))));
            m.put("state", obj == null ? null : obj.get("state"));
            List<Map<String, Object>> bad = basisProblems(List.of(ref));
            m.put("blocking", bad.isEmpty() ? null : bad.get(0).get("reason"));
            refs.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("kind", "report");
        out.put("id", id);
        out.put("title", r.get("title"));
        out.put("classification", r.get("classification"));
        out.put("status", r.get("status"));
        out.put("sections", sections);
        out.put("distribution", payload.get("distribution"));
        out.put("refs", refs);
        return out;
    }

    /** 报告审批的回调：通过 → APPROVED（等待签发）；驳回、撤回 → DRAFT。 */
    public ApprovalHandler publishHandler() {
        return new ApprovalHandler() {
            @Override
            public String bizType() {
                return PUBLISH_TYPE;
            }

            /**
             * 审批通过：提交时带了分发范围的，审批通过即签发（决策 10 方案 A；人员充足的组织在流程最后加“签发官”节点，即方案 B），
             * 签发人为最后一位审批人；没带分发范围的旧式提交，转为 APPROVED 等作者签发。
             */
            @Override
            @SuppressWarnings("unchecked")
            public void onApproved(Context c) {
                jdbc.update("UPDATE biz_report SET status = 'APPROVED', updated_at = ?, version = version + 1 WHERE id = ? AND status = 'IN_REVIEW'",
                        Sql.ts(clock.instant()), c.bizId());
                if (c.payload().get("distribution") instanceof Map<?, ?> dist) {
                    publish(c.bizId(), (Map<String, Object>) dist);
                }
            }

            @Override
            public Map<String, Object> view(Context c) {
                return approvalView(c.bizId(), c.payload());
            }

            /** 同意前核查依据（评审 Z27）：依据失效时不能按提交的内容通过，审批人应退回，由作者改正后重新提交。 */
            @Override
            @SuppressWarnings("unchecked")
            public void beforeApprove(Context c) {
                Object refs = c.payload().get("refs");
                if (refs instanceof List<?> l) {
                    requireSoundBasis((List<Map<String, Object>>) l);
                }
            }

            @Override
            public void onRejected(Context c) {
                jdbc.update("UPDATE biz_report SET status = 'DRAFT', updated_at = ?, version = version + 1 WHERE id = ? AND status = 'IN_REVIEW'",
                        Sql.ts(clock.instant()), c.bizId());
            }
        };
    }

    /** 起草时可作为资料的引用类型（告警、证据由模型引擎按素材读取，暂不作为起草资料）。 */
    private static final Set<String> DRAFT_TYPES = Set.of("assessment", "entity", "relation");

    /**
     * 组装起草请求（{@code POST /reports/{id}/draft}）：章节标题、分析员说明、资料对象（请求中指定的，或该章节引用的，
     * 或整份报告引用的，最多 30 个）。报告必须是草稿状态。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> draftRequest(String id, Map<String, Object> in) {
        Map<String, Object> r = jdbc.queryForList("SELECT status, body, title FROM biz_report WHERE id = ?", id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
        if (!"DRAFT".equals(r.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.state", r.get("status")));
        }
        String key = Json.text(in, "section_key", 48, true);
        Map<String, Object> body;
        try {
            body = new com.fasterxml.jackson.databind.ObjectMapper().readValue(String.valueOf(r.get("body")), Map.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        List<Map<String, Object>> sections = (List<Map<String, Object>>) body.getOrDefault("sections", List.of());
        Map<String, Object> section = sections.stream().filter(x -> key.equals(x.get("key"))).findFirst()
                .orElseThrow(() -> Json.bad("section_key"));
        List<Map<String, Object>> objects = new ArrayList<>();
        if (in.get("objects") instanceof List<?> l && !l.isEmpty()) {
            objects.addAll(Json.maps(l, "objects"));
        } else {
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            List<Map<String, Object>> pool = new ArrayList<>((List<Map<String, Object>>) section.getOrDefault("refs", List.of()));
            if (pool.isEmpty()) {
                for (Map<String, Object> sec : sections) {
                    pool.addAll((List<Map<String, Object>>) sec.getOrDefault("refs", List.of()));
                }
            }
            for (Map<String, Object> ref : pool) {
                String type = String.valueOf(ref.get("type"));
                if (DRAFT_TYPES.contains(type) && seen.add(type + ":" + ref.get("id")) && objects.size() < 30) {
                    objects.add(Map.of("type", type, "id", String.valueOf(ref.get("id"))));
                }
            }
        }
        if (objects.isEmpty() || objects.size() > 30) {
            throw Json.bad("objects");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("title", Json.text(section, "title", 128, true));
        if (in.get("instructions") != null) {
            out.put("instructions", Json.text(in, "instructions", 1000, false));
        }
        if (in.get("language") != null) {
            out.put("language", Json.text(in, "language", 8, false));
        }
        out.put("objects", objects);
        out.put("session_id", id);
        return out;
    }

    // ---------------------------------------------------------------- 签发、撤销、归档

    /**
     * 签发：读取引用对象的当前内容，冻结快照、生成 PDF、发出事件（同一事务）。
     * 签发不提升任何对象（决策 2 方案 B）：报告被采纳不等于引用的事实已核实，核实走关系确认或结论审批中的逐条勾选。
     * 请求：{@code require_ack}（是否要求回执），{@code recipients}（默认本组织全体）。
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> publish(String id, Map<String, Object> body) {
        Map<String, Object> r = lock(id);
        if (!"APPROVED".equals(r.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.state", r.get("status")));
        }
        BasiraContext ctx = ContextHolder.require();
        Map<String, Object> content = parse(r.get("body").toString());
        requireSoundBasis(submittedRefs(content)); // 签发前依据核查（评审 Z27）
        List<Map<String, Object>> refContents = new ArrayList<>();
        for (Map<String, Object> s : (List<Map<String, Object>>) content.get("sections")) {
            for (Map<String, Object> ref : (List<Map<String, Object>>) s.getOrDefault("refs", List.of())) {
                String type = (String) ref.get("type");
                String rid = (String) ref.get("id");
                Map<String, Object> obj = switch (type) {
                    case "assessment" -> data.assessment(rid);
                    case "entity" -> data.entity(rid);
                    case "relation" -> data.relation(rid);
                    case "alert" -> alerts.get(rid);
                    default -> null;
                };
                Map<String, Object> rc = new LinkedHashMap<>();
                rc.put("type", type);
                rc.put("id", rid);
                rc.put("referenced_version", ref.get("version"));
                rc.put("content", obj);
                refContents.add(rc);
            }
        }
        Instant now = clock.instant();
        List<Map<String, String>> blocks = pdfBlocks(r, content, refContents, displayTime(now, reportZone));
        byte[] file = pdf.render((String) r.get("classification"), blocks);
        // 同一份内容生成 Word（待确认问题第 41 项）；阿拉伯文段落为从右到左
        byte[] docx = com.basira.sdk.doc.Docx.build((String) r.get("classification"), (String) r.get("title"), blocks,
                com.basira.sdk.doc.Docx.Fonts.DEFAULT, now);
        jdbc.update("""
                INSERT INTO biz_report_snapshot (report_id, org_id, title, classification, body, ref_contents, pdf, pdf_sha256,
                  docx, docx_sha256, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, ctx.orgId(), r.get("title"),
                r.get("classification"), Sql.jsonb(content), Sql.jsonb(refContents), file, Digests.sha256Hex(file), docx,
                Digests.sha256Hex(docx), Sql.ts(now));
        jdbc.update("""
                UPDATE biz_report SET status = 'PUBLISHED', published_at = ?, published_by = ?, updated_at = ?, version = version + 1
                WHERE id = ?""", Sql.ts(now), ctx.actorId(), Sql.ts(now), id);
        Object recipients = body.get("recipients") == null ? List.of(Map.of("kind", "ORG", "org_id", ctx.orgId()))
                : recipients(body.get("recipients"), ctx.orgId());
        // 分发范围随报告保存，本组织内阅读受它控制（评审 Z29）
        jdbc.update("UPDATE biz_report SET recipients = ? WHERE id = ?", Sql.jsonb(recipients), id);
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("report_id", id);
        d.put("title", r.get("title"));
        d.put("author_id", r.get("author_id"));
        d.put("require_ack", Boolean.TRUE.equals(body.get("require_ack")));
        d.put("recipients", recipients);
        events.publish(TOPIC, id, "biz.report.published", d);
        return get(id);
    }

    private static List<Map<String, Object>> recipients(Object raw, String org) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : Json.maps(raw, "recipients")) {
            switch (String.valueOf(r.get("kind"))) {
                case "ACCOUNT" -> out.add(Map.of("kind", "ACCOUNT", "account_id", Json.text(r, "account_id", 48, true)));
                case "ROLE" -> out.add(Map.of("kind", "ROLE", "org_id", org, "role_code", Json.text(r, "role_code", 48, true)));
                case "ORG" -> out.add(Map.of("kind", "ORG", "org_id", org));
                default -> throw Json.bad("recipients");
            }
        }
        if (out.isEmpty() || out.size() > 500) {
            throw Json.bad("recipients");
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, String>> pdfBlocks(Map<String, Object> r, Map<String, Object> content,
                                                       List<Map<String, Object>> refs, String publishedAt) {
        List<Map<String, String>> b = new ArrayList<>();
        b.add(Map.of("style", "title", "text", String.valueOf(r.get("title"))));
        b.add(Map.of("style", "meta", "text", "Report " + r.get("id") + " | " + r.get("classification") + " | " + publishedAt));
        for (Map<String, Object> s : (List<Map<String, Object>>) content.get("sections")) {
            b.add(Map.of("style", "heading", "text", String.valueOf(s.get("title"))));
            b.add(Map.of("style", "text", "text", String.valueOf(s.getOrDefault("content", ""))));
            // 已确认的 AI 起草段落（评审 Z40）：保留标识和引用；待确认的不会出现在这里（不能提交）
            for (Map<String, Object> d : (List<Map<String, Object>>) s.getOrDefault("ai_drafts", List.of())) {
                if (!"CONFIRMED".equals(d.get("status"))) {
                    continue;
                }
                b.add(Map.of("style", "meta", "text", "[AI-assisted draft" + (Boolean.TRUE.equals(d.get("edited")) ? ", edited" : "")
                        + ", confirmed by " + d.get("confirmed_by") + " " + d.get("confirmed_at") + "]"));
                b.add(Map.of("style", "text", "text", String.valueOf(d.get("text"))));
                List<String> cites = new ArrayList<>();
                for (Map<String, Object> c : (List<Map<String, Object>>) d.getOrDefault("citations", List.of())) {
                    cites.add("[" + c.getOrDefault("label", "?") + "] " + c.getOrDefault("type", "") + " "
                            + c.getOrDefault("object_id", c.getOrDefault("asset_id", "")));
                }
                if (!cites.isEmpty()) {
                    b.add(Map.of("style", "meta", "text", "Sources: " + String.join("; ", cites)));
                }
            }
        }
        if (!refs.isEmpty()) {
            b.add(Map.of("style", "heading", "text", "References"));
            for (Map<String, Object> ref : refs) {
                Map<String, Object> c = (Map<String, Object>) ref.get("content");
                String label = c == null ? "" : String.valueOf(c.getOrDefault("label", c.getOrDefault("title", c.getOrDefault("type", ""))));
                b.add(Map.of("style", "meta", "text", ref.get("type") + " " + ref.get("id")
                        + (c == null ? "" : " v" + c.get("version") + " " + label)));
            }
        }
        return b;
    }

    @Transactional
    public Map<String, Object> revoke(String id, Map<String, Object> body) {
        String reason = Json.text(body, "reason", 2000, true);
        Map<String, Object> r = lock(id);
        if (!"PUBLISHED".equals(r.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.state", r.get("status")));
        }
        jdbc.update("UPDATE biz_report SET status = 'REVOKED', revoked_reason = ?, updated_at = ?, version = version + 1 WHERE id = ?",
                reason, Sql.ts(clock.instant()), id);
        events.publish(TOPIC, id, "biz.report.revoked", Map.of("report_id", id, "title", r.get("title"), "reason", reason));
        return get(id);
    }

    @Transactional
    public Map<String, Object> archive(String id) {
        Map<String, Object> r = lock(id);
        if (!"PUBLISHED".equals(r.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.state", r.get("status")));
        }
        jdbc.update("UPDATE biz_report SET status = 'ARCHIVED', updated_at = ?, version = version + 1 WHERE id = ?", Sql.ts(clock.instant()), id);
        return get(id);
    }

    // ---------------------------------------------------------------- 跨组织交付

    /** 发起跨组织交付审批：{@code target_org_id}、可选 {@code expires_at}、{@code target_accounts}。 */
    @Transactional
    public Map<String, Object> crossOrg(String id, Map<String, Object> body) {
        Map<String, Object> r = lock(id);
        if (!"PUBLISHED".equals(r.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.report.state", r.get("status")));
        }
        String target = Json.text(body, "target_org_id", 32, true);
        if (target.equals(ContextHolder.require().orgId()) || Orgs.isReserved(target)) {
            throw Json.bad("target_org_id");
        }
        // 目标组织必须是状态正常的租户组织（评审 Z30）
        if (directory != null && !directory.activeTenantOrgs().contains(target)) {
            throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.report.target-org-unknown", target));
        }
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("target_org_id", target);
        // 期限：默认、最长 90 天（评审 Z30：原来没有上限）
        Instant max = clock.instant().plus(CROSS_ORG_MAX);
        Instant exp = max;
        if (body.get("expires_at") != null) {
            try {
                exp = Instant.parse(body.get("expires_at").toString());
            } catch (java.time.format.DateTimeParseException e) {
                throw Json.bad("expires_at");
            }
            if (!exp.isAfter(clock.instant())) {
                throw Json.bad("expires_at");
            }
            if (exp.isAfter(max.plusSeconds(60))) {
                throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.report.grant-too-long", CROSS_ORG_MAX.toDays()));
            }
        }
        p.put("expires_at", exp.toString());
        if (body.get("target_accounts") != null) {
            List<String> accounts = Json.strings(body.get("target_accounts"), "target_accounts", 200, 48);
            // 指定的接收人必须属于目标组织
            if (directory != null && !accounts.isEmpty()) {
                List<String> outside = new ArrayList<>(accounts);
                directory.byIds(accounts).stream().filter(a -> target.equals(a.orgId())).forEach(a -> outside.remove(a.id()));
                if (!outside.isEmpty()) {
                    throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.report.target-account-outside", String.join(",", outside)));
                }
            }
            p.put("target_accounts", accounts);
        }
        Optional<String> ap = approvals.submit(new ApprovalEngine.Submission(CROSS_ORG_TYPE, id, ((Number) r.get("version")).intValue(),
                "跨组织交付：" + r.get("title") + " → " + target, p));
        if (ap.isEmpty()) {
            crossOrgApproved(id, null, p);
            return Map.of("approved", true);
        }
        return Map.of("approval_id", ap.get());
    }

    private void crossOrgApproved(String id, String approvalId, Map<String, Object> p) {
        Map<String, Object> r = lock(id);
        if (!"PUBLISHED".equals(r.get("status"))) {
            return; // 审批期间报告已撤销
        }
        Map<String, Object> d = new LinkedHashMap<>(p);
        d.put("report_id", id);
        d.put("title", r.get("title"));
        d.put("approval_id", approvalId == null ? "none:" + Ids.ulid() : approvalId);
        events.publish(TOPIC, id, "biz.report.cross-org-approved", d);
    }

    public ApprovalHandler crossOrgHandler() {
        return new ApprovalHandler() {
            @Override
            public String bizType() {
                return CROSS_ORG_TYPE;
            }

            @Override
            public void onApproved(Context c) {
                crossOrgApproved(c.bizId(), c.approvalId(), c.payload());
            }

            @Override
            public void onRejected(Context c) {
            }
        };
    }

    // ---------------------------------------------------------------- 查询、快照

    public List<Map<String, Object>> list(String status) {
        BasiraContext ctx = ContextHolder.require();
        return jdbc.query("""
                SELECT id, org_id, template_id, title, classification, status, author_id, published_at, published_by, revoked_reason,
                  created_at, updated_at, version, recipients, NULL::jsonb AS body FROM biz_report WHERE status = coalesce(?, status)
                ORDER BY updated_at DESC LIMIT 200""", (rs, i) -> readable(rs, ctx) ? row(rs) : null, status)
                .stream().filter(java.util.Objects::nonNull).toList();
    }

    /**
     * 已签发（含已撤销、已归档）的报告按分发范围阅读（评审 Z29）：分发给本组织全体、本人、本人持有的角色时可读；
     * 作者、签发人和能撤销报告的人（审核员）始终可读。草稿和审批中的报告不受影响。签发早于分发范围记录的报告视为全体。
     */
    private static boolean readable(ResultSet rs, BasiraContext ctx) throws SQLException {
        String status = rs.getString("status");
        if (!List.of("PUBLISHED", "REVOKED", "ARCHIVED").contains(status)) {
            return true;
        }
        String me = ctx.actorId();
        if (me.equals(rs.getString("author_id")) || me.equals(rs.getString("published_by")) || ctx.hasPermission(REVOKE)) {
            return true;
        }
        List<Object> rec = Sql.list(rs, "recipients");
        if (rec == null || rec.isEmpty()) {
            return true;
        }
        java.util.Set<String> myRoles = new java.util.HashSet<>();
        for (String r : ctx.roles()) {
            myRoles.add(r.contains(":") ? r.substring(r.indexOf(':') + 1) : r);
        }
        for (Object o : rec) {
            if (!(o instanceof Map<?, ?> r)) {
                continue;
            }
            switch (String.valueOf(r.get("kind"))) {
                case "ORG" -> {
                    return true;
                }
                case "ACCOUNT" -> {
                    if (me.equals(r.get("account_id"))) {
                        return true;
                    }
                }
                case "ROLE" -> {
                    if (myRoles.contains(String.valueOf(r.get("role_code")))) {
                        return true;
                    }
                }
                default -> { }
            }
        }
        return false;
    }

    /** 本人能否阅读该报告（快照、导出同样适用）。 */
    private void requireReadable(String id) {
        BasiraContext ctx = ContextHolder.require();
        Boolean ok = jdbc.query("SELECT status, author_id, published_by, recipients FROM biz_report WHERE id = ?",
                (rs, i) -> readable(rs, ctx), id).stream().findFirst().orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
        if (!ok) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
    }

    public Map<String, Object> get(String id) {
        requireReadable(id);
        Map<String, Object> r = jdbc.query("SELECT * FROM biz_report WHERE id = ?", (rs, i) -> row(rs), id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
        r.put("pending_approval", approvals.pending(PUBLISH_TYPE, id).or(() -> approvals.pending(CROSS_ORG_TYPE, id)).orElse(null));
        return r;
    }

    private Map<String, Object> lock(String id) {
        List<Map<String, Object>> l = jdbc.queryForList("SELECT * FROM biz_report WHERE id = ? FOR UPDATE", id);
        if (l.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        return l.get(0);
    }

    /** 快照（JSON）。本组织读取，或通知交付服务凭有效授权读取（{@code grantId} 非空时先向通知交付服务核对）。 */
    public Map<String, Object> snapshot(String id, String grantId) {
        checkGrant(id, grantId);
        return jdbc.query("SELECT * FROM biz_report_snapshot WHERE report_id = ?", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("report_id", rs.getString("report_id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("title", rs.getString("title"));
            m.put("classification", rs.getString("classification"));
            m.put("body", Sql.map(rs, "body"));
            // 跨组织查看只给正文（评审 Z30）：引用对象的原始内容（实体、关系、结论全文）不随报告出组织
            m.put("ref_contents", grantId == null ? Sql.list(rs, "ref_contents") : List.of());
            m.put("pdf_sha256", rs.getString("pdf_sha256"));
            m.put("docx_sha256", rs.getString("docx_sha256"));
            m.put("created_at", Sql.iso(rs, "created_at"));
            return m;
        }, id).stream().findFirst().orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
    }

    /** 已签发报告的标题、密级和各节正文（供数据知识服务写入知识库；调用方在报告所属组织的上下文中）。 */
    public Map<String, Object> publishedText(String id) {
        return jdbc.query("""
                SELECT s.report_id, s.org_id, s.title, s.classification, s.body FROM biz_report_snapshot s
                JOIN biz_report r ON r.id = s.report_id WHERE s.report_id = ? AND r.status = 'PUBLISHED'""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("report_id", rs.getString("report_id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("title", rs.getString("title"));
            m.put("classification", rs.getString("classification"));
            List<Map<String, Object>> sections = new java.util.ArrayList<>();
            Object raw = Sql.map(rs, "body").get("sections");
            if (raw instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> sec) {
                        Map<String, Object> x = new LinkedHashMap<>();
                        x.put("title", sec.get("title"));
                        x.put("content", sec.get("content"));
                        sections.add(x);
                    }
                }
            }
            m.put("sections", sections);
            return m;
        }, id).stream().findFirst().orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
    }

    public byte[] snapshotPdf(String id, String grantId) {
        checkGrant(id, grantId);
        return jdbc.query("SELECT pdf FROM biz_report_snapshot WHERE report_id = ?", (rs, i) -> rs.getBytes(1), id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
    }

    /** Word 快照。只供本组织导出：跨组织交付只提供带逐页水印的 PDF。签发早于 Word 功能的报告没有 Word。 */
    public byte[] snapshotDocx(String id) {
        requireReadable(id);
        byte[] b = jdbc.query("SELECT docx FROM biz_report_snapshot WHERE report_id = ?", (rs, i) -> rs.getBytes(1), id).stream()
                .findFirst().orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
        if (b == null) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        return b;
    }

    private void checkGrant(String id, String grantId) {
        if (grantId == null) {
            requireReadable(id); // 本组织：按分发范围（评审 Z29）
            return;
        }
        String status = jdbc.queryForList("SELECT status FROM biz_report WHERE id = ?", String.class, id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
        if (!"PUBLISHED".equals(status) && !"ARCHIVED".equals(status)) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        if (!ntf.grantValid(ContextHolder.require().orgId(), grantId, id)) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("template_id", rs.getString("template_id"));
        m.put("title", rs.getString("title"));
        m.put("classification", rs.getString("classification"));
        m.put("status", rs.getString("status"));
        m.put("author_id", rs.getString("author_id"));
        m.put("body", Sql.map(rs, "body"));
        m.put("published_at", Sql.iso(rs, "published_at"));
        m.put("published_by", rs.getString("published_by"));
        m.put("revoked_reason", rs.getString("revoked_reason"));
        m.put("recipients", Sql.list(rs, "recipients"));
        m.put("created_at", Sql.iso(rs, "created_at"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        m.put("version", rs.getInt("version"));
        return m;
    }

    /**
     * AI 起草段落（评审 Z40）：{@code sections[].ai_drafts[] = {id, turn_id, text, original_text, citations, unsupported,
     * status: PENDING | CONFIRMED, created_by, created_at, confirmed_by, confirmed_at, edited}}。
     * 起草人、确认人、时间和原始文字由本服务按上一版本填写，不采信客户端：新段落一律为 PENDING；
     * 从 PENDING 改为 CONFIRMED 时记录当前账号；没有依据（unsupported）且未经修改的段落确认时必须带 {@code ack_unsupported}。
     */
    @SuppressWarnings("unchecked")
    private void stampDrafts(Map<String, Object> content, Map<String, Object> previous) {
        Map<String, Map<String, Object>> prev = new HashMap<>();
        for (Map<String, Object> sec : (List<Map<String, Object>>) previous.getOrDefault("sections", List.of())) {
            for (Map<String, Object> d : (List<Map<String, Object>>) sec.getOrDefault("ai_drafts", List.of())) {
                if (d.get("id") instanceof String did) {
                    prev.put(did, d);
                }
            }
        }
        String actor = ContextHolder.require().actorId();
        String now = clock.instant().toString();
        Set<String> ids = new java.util.HashSet<>();
        for (Map<String, Object> sec : (List<Map<String, Object>>) content.get("sections")) {
            List<Map<String, Object>> out = new ArrayList<>();
            for (Map<String, Object> d : Json.maps(sec.get("ai_drafts"), "ai_drafts")) {
                Map<String, Object> old = d.get("id") instanceof String did ? prev.get(did) : null;
                Map<String, Object> n = new LinkedHashMap<>();
                String text = Json.text(d, "text", 20_000, true);
                if (old == null) {
                    // 客户端生成的段落 ID（AID- 开头）沿用，自动保存期间重复提交不会产生重复段落
                    n.put("id", d.get("id") instanceof String cid && cid.matches("AID-[A-Za-z0-9-]{8,40}") ? cid
                            : com.basira.sdk.core.id.Ids.next("AID"));
                    n.put("turn_id", Json.text(d, "turn_id", 48, false));
                    n.put("original_text", text);
                    n.put("citations", citations(d.get("citations")));
                    n.put("unsupported", Boolean.TRUE.equals(d.get("unsupported")));
                    n.put("created_by", actor);
                    n.put("created_at", now);
                    n.put("status", "PENDING");
                } else {
                    for (String k : List.of("id", "turn_id", "original_text", "citations", "unsupported", "created_by", "created_at",
                            "status", "confirmed_by", "confirmed_at")) {
                        if (old.get(k) != null) {
                            n.put(k, old.get(k));
                        }
                    }
                }
                if (!ids.add((String) n.get("id"))) {
                    throw Json.bad("ai_drafts.id");
                }
                n.put("text", text);
                boolean edited = !text.equals(n.get("original_text"));
                n.put("edited", edited);
                // 确认只能针对已保存过的段落：新加入的段落一律待确认
                if (old != null && "CONFIRMED".equals(d.get("status")) && !"CONFIRMED".equals(n.get("status"))) {
                    if (Boolean.TRUE.equals(n.get("unsupported")) && !edited && !Boolean.TRUE.equals(d.get("ack_unsupported"))) {
                        throw Json.bad("ai_drafts.ack_unsupported");
                    }
                    n.put("status", "CONFIRMED");
                    n.put("confirmed_by", actor);
                    n.put("confirmed_at", now);
                } else if ("PENDING".equals(d.get("status")) && "CONFIRMED".equals(n.get("status"))) {
                    n.put("status", "PENDING");
                    n.remove("confirmed_by");
                    n.remove("confirmed_at");
                }
                out.add(n);
            }
            if (out.isEmpty()) {
                sec.remove("ai_drafts");
            } else {
                sec.put("ai_drafts", out);
            }
        }
    }

    private static List<Map<String, Object>> citations(Object raw) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> c : Json.maps(raw, "ai_drafts.citations")) {
            if (out.size() == 50) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            for (String k : List.of("label", "type", "object_id", "asset_id", "segment_id", "title")) {
                if (c.get(k) != null) {
                    m.put(k, Json.text(c, k, k.equals("title") ? 300 : 48, false));
                }
            }
            out.add(m);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static long pendingDrafts(Map<String, Object> content) {
        return ((List<Map<String, Object>>) content.getOrDefault("sections", List.of())).stream()
                .flatMap(sec -> ((List<Map<String, Object>>) sec.getOrDefault("ai_drafts", List.of())).stream())
                .filter(d -> !"CONFIRMED".equals(d.get("status"))).count();
    }

    private Map<String, Object> parse(String s) {
        try {
            return json.readValue(s, new TypeReference<>() { });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
