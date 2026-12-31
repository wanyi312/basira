package com.basira.biz.ontology;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.event.EventPublisher;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 本体（8.1）：平台级，由公共数据管理员维护。草稿提交后由另一名公共数据管理员审批（审批属于 PUBLIC 组织），
 * 通过后发布新版本并发出 {@code biz.ontology.published}。编码只能新增或停用，不能删除。
 */
public class OntologyService implements ApprovalHandler {

    public static final String MANAGE = "biz.ontology:manage";
    public static final String BIZ_TYPE = "ontology_publish";
    private static final Pattern CODE = Pattern.compile("[a-z][a-z0-9_]{1,47}");
    private static final Set<String> DATA_TYPES = Set.of("TEXT", "NUMBER", "DATE", "ENUM", "COORD", "IDENTIFIER");

    private final JdbcTemplate jdbc;
    private final ObjectProvider<ApprovalEngine> approvals;
    private final EventPublisher events;
    private final ObjectMapper json;
    private final Clock clock;
    private final AtomicReference<Ontology> current = new AtomicReference<>();

    public OntologyService(JdbcTemplate jdbc, ObjectProvider<ApprovalEngine> approvals, EventPublisher events, ObjectMapper json,
                           Clock clock) {
        this.jdbc = jdbc;
        this.approvals = approvals;
        this.events = events;
        this.json = json;
        this.clock = clock;
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    /** 当前发布的本体（内存缓存；发布新版本时更新，其他实例收到事件后刷新）。 */
    public Ontology current() {
        Ontology o = current.get();
        if (o == null) {
            o = reload();
        }
        return o;
    }

    public Ontology reload() {
        Map<String, Object> v = version(null);
        Ontology o = new Ontology((Integer) v.get("version"), content(v));
        current.set(o);
        return o;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> content(Map<String, Object> v) {
        return (Map<String, Object>) v.get("content");
    }

    /** 发布的版本；{@code version} 为空时取最新。 */
    public Map<String, Object> version(Integer version) {
        List<Map<String, Object>> l = jdbc.query("SELECT version, content::text AS c, published_at FROM bo_ontology WHERE status = 'PUBLISHED'"
                + (version == null ? " ORDER BY version DESC LIMIT 1" : " AND version = ?"), (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("version", rs.getInt("version"));
                    m.put("content", parse(rs.getString("c")));
                    m.put("published_at", Sql.iso(rs, "published_at"));
                    return m;
                }, version == null ? new Object[0] : new Object[] {version});
        if (l.isEmpty()) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
        return l.get(0);
    }

    /** 对外格式（《数据知识服务详细设计》10.3）：内容加上版本号，实体和关系类型带英文名称（模型引擎生成提示词用）。 */
    @SuppressWarnings("unchecked")
    public Map<String, Object> export(Integer version) {
        Map<String, Object> v = version(version);
        Map<String, Object> out = new LinkedHashMap<>(content(v));
        out.put("version", v.get("version"));
        for (String k : List.of("entity_types", "relation_types")) {
            List<Map<String, Object>> list = new ArrayList<>();
            for (Map<String, Object> t : (List<Map<String, Object>>) out.getOrDefault(k, List.of())) {
                Map<String, Object> c = new LinkedHashMap<>(t);
                if (c.get("names") instanceof Map<?, ?> n && n.get("en") != null) {
                    c.putIfAbsent("name_en", n.get("en"));
                }
                list.add(c);
            }
            out.put(k, list);
        }
        return out;
    }

    public Map<String, Object> adminView() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("published", version(null));
        out.put("draft", draft().orElse(null));
        return out;
    }

    private java.util.Optional<Map<String, Object>> draft() {
        return jdbc.query("""
                SELECT version, status, content::text AS c, note, created_by, updated_at, approval_id, row_version
                FROM bo_ontology WHERE status <> 'PUBLISHED'""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("version", rs.getInt("version"));
            m.put("status", rs.getString("status"));
            m.put("content", parse(rs.getString("c")));
            m.put("note", rs.getString("note"));
            m.put("created_by", rs.getString("created_by"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            m.put("approval_id", rs.getString("approval_id"));
            m.put("row_version", rs.getInt("row_version"));
            return m;
        }).stream().findFirst();
    }

    /** 保存草稿（没有草稿时新建，版本号为最新发布版本 + 1）。审批中的草稿不能修改。 */
    @Transactional
    public Map<String, Object> saveDraft(Map<String, Object> body) {
        requireCurator();
        Map<String, Object> content = Json.map(body, "content", true);
        String note = Json.text(body, "note", 1000, false);
        validate(content, content(version(null)));
        var d = draft();
        String actor = ContextHolder.require().actorId();
        if (d.isEmpty()) {
            Integer next = jdbc.queryForObject("SELECT max(version) + 1 FROM bo_ontology", Integer.class);
            jdbc.update("""
                    INSERT INTO bo_ontology (version, status, content, note, created_by, updated_at) VALUES (?, 'DRAFT', ?, ?, ?, ?)""",
                    next, Sql.jsonb(content), note, actor, Sql.ts(clock.instant()));
        } else {
            if (!"DRAFT".equals(d.get().get("status"))) {
                throw new BasiraException(BizErrors.LOCKED);
            }
            int expected = Json.integer(body, "row_version", 1, Integer.MAX_VALUE, true);
            int n = jdbc.update("""
                    UPDATE bo_ontology SET content = ?, note = ?, updated_at = ?, row_version = row_version + 1
                    WHERE version = ? AND status = 'DRAFT' AND row_version = ?""", Sql.jsonb(content), note,
                    Sql.ts(clock.instant()), d.get().get("version"), expected);
            if (n == 0) {
                throw new BasiraException(BizErrors.VERSION_CONFLICT);
            }
        }
        return draft().orElseThrow();
    }

    @Transactional
    public Map<String, Object> submit() {
        requireCurator();
        Map<String, Object> d = draft().orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
        if (!"DRAFT".equals(d.get("status"))) {
            throw new BasiraException(BizErrors.LOCKED);
        }
        int v = (Integer) d.get("version");
        String approvalId = approvals.getObject().submit(new ApprovalEngine.Submission(BIZ_TYPE, "ontology-v" + v, v,
                "本体第 " + v + " 版", Map.of("version", v))).orElseThrow();
        jdbc.update("UPDATE bo_ontology SET status = 'PENDING_APPROVAL', approval_id = ?, row_version = row_version + 1 WHERE version = ?",
                approvalId, v);
        return draft().orElseThrow();
    }

    private static void requireCurator() {
        if (!Orgs.PUBLIC.equals(ContextHolder.require().orgId())) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
    }

    @Override
    public void onApproved(Context c) {
        int v = ((Number) c.payload().get("version")).intValue();
        jdbc.update("UPDATE bo_ontology SET status = 'PUBLISHED', published_at = ?, row_version = row_version + 1 WHERE version = ?",
                Sql.ts(clock.instant()), v);
        events.publish(ApprovalEngine.TOPIC, "ontology-" + v, "biz.ontology.published", Map.of("version", v));
        current.set(null);
    }

    @Override
    public void onRejected(Context c) {
        int v = ((Number) c.payload().get("version")).intValue();
        jdbc.update("UPDATE bo_ontology SET status = 'DRAFT', approval_id = NULL, row_version = row_version + 1 WHERE version = ?", v);
    }

    // ---------------------------------------------------------------- 校验

    @SuppressWarnings("unchecked")
    void validate(Map<String, Object> c, Map<String, Object> published) {
        List<Map<String, Object>> entities = Json.maps(c.get("entity_types"), "entity_types");
        List<Map<String, Object>> relations = Json.maps(c.get("relation_types"), "relation_types");
        List<Map<String, Object>> tags = Json.maps(c.get("method_tags"), "method_tags");
        if (entities.isEmpty() || entities.size() > 500 || relations.size() > 500 || tags.size() > 500) {
            throw Json.bad("entity_types");
        }
        Map<String, String> parents = new HashMap<>();
        Map<String, Set<String>> props = new HashMap<>();
        for (Map<String, Object> e : entities) {
            String code = code(e, "entity_types");
            if (parents.containsKey(code)) {
                throw invalid("duplicate", code);
            }
            parents.put(code, e.get("parent") instanceof String p ? p : null);
            Set<String> pc = new HashSet<>();
            for (Map<String, Object> p : Json.maps(e.get("properties"), "properties")) {
                String pcode = code(p, "properties");
                if (!pc.add(pcode) || !DATA_TYPES.contains(String.valueOf(p.getOrDefault("data_type", "TEXT")))) {
                    throw invalid("property", code + "." + pcode);
                }
                if (p.get("pattern") instanceof String pat) {
                    try {
                        Pattern.compile(pat);
                    } catch (RuntimeException x) {
                        throw invalid("pattern", code + "." + pcode);
                    }
                }
            }
            props.put(code, pc);
        }
        for (Map.Entry<String, String> e : parents.entrySet()) {
            Set<String> seen = new HashSet<>();
            String p = e.getValue();
            while (p != null) {
                if (!parents.containsKey(p) || !seen.add(p) || p.equals(e.getKey())) {
                    throw invalid("parent", e.getKey());
                }
                p = parents.get(p);
            }
        }
        Set<String> relCodes = new HashSet<>();
        for (Map<String, Object> r : relations) {
            String code = code(r, "relation_types");
            if (!relCodes.add(code)) {
                throw invalid("duplicate", code);
            }
            if (r.get("inverse_code") instanceof String inv && (!CODE.matcher(inv).matches() || !relCodes.add(inv))) {
                throw invalid("inverse_code", code);
            }
            for (String k : List.of("subject_types", "object_types")) {
                for (String t : Json.strings(r.get(k), k, 100, 48)) {
                    if (!parents.containsKey(t)) {
                        throw invalid(k, code + ":" + t);
                    }
                }
            }
        }
        Set<String> tagCodes = new HashSet<>();
        for (Map<String, Object> t : tags) {
            String code = code(t, "method_tags");
            if (!tagCodes.add(code)) {
                throw invalid("duplicate", code);
            }
            // 说明是给模型的定义（doc/航迹参与交叉印证设计.md 3.2）；名称至少要有中文或英文
            Json.text(t, "description", 1000, false);
            if (!(t.get("names") instanceof Map<?, ?> n) || (n.get("zh") == null && n.get("en") == null)
                    || (t.get("disabled") != null && !(t.get("disabled") instanceof Boolean))) {
                throw invalid("method_tag", code);
            }
        }
        // 已发布的编码不能删除（可以停用）
        for (Map<String, Object> e : (List<Map<String, Object>>) published.getOrDefault("entity_types", List.of())) {
            String code = (String) e.get("code");
            if (!parents.containsKey(code)) {
                throw invalid("removed", code);
            }
            for (Map<String, Object> p : (List<Map<String, Object>>) e.getOrDefault("properties", List.of())) {
                if (!props.get(code).contains((String) p.get("code"))) {
                    throw invalid("removed", code + "." + p.get("code"));
                }
            }
        }
        for (Map<String, Object> r : (List<Map<String, Object>>) published.getOrDefault("relation_types", List.of())) {
            if (!relCodes.contains((String) r.get("code"))) {
                throw invalid("removed", (String) r.get("code"));
            }
        }
        for (Map<String, Object> t : (List<Map<String, Object>>) published.getOrDefault("method_tags", List.of())) {
            if (!tagCodes.contains((String) t.get("code"))) {
                throw invalid("removed", (String) t.get("code"));
            }
        }
    }

    private static String code(Map<String, Object> m, String field) {
        String c = Json.text(m, "code", 48, true);
        if (!CODE.matcher(c).matches()) {
            throw Json.bad(field);
        }
        return c;
    }

    private static BasiraException invalid(String what, String code) {
        return new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.ontology.invalid", what, code));
    }

    private Map<String, Object> parse(String s) {
        try {
            return json.readValue(s, new TypeReference<>() { });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
