package com.basira.biz.publicgraph;

import com.basira.biz.client.DataClient;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.support.OrgScope;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 公共图谱管理（8.2）。组织分析员提交公共对象的错误报告（报告行属于 PUBLIC，经数据库函数写入）；
 * 公共数据管理员合并公共实体、否决与恢复公共关系、处理错误报告。修正以本服务身份调用数据服务，对象标记 curated。
 */
public class PublicGraphService {

    public static final String READ = "biz.public-graph:read";
    public static final String REPORT = "biz.public-graph:report-issue";
    public static final String CURATE = "biz.public-graph:curate";

    private final JdbcTemplate jdbc;
    private final DataClient data;
    private final EventPublisher events;
    private final OrgScope orgScope;
    private final Clock clock;

    public PublicGraphService(JdbcTemplate jdbc, DataClient data, EventPublisher events, OrgScope orgScope, Clock clock) {
        this.jdbc = jdbc;
        this.data = data;
        this.events = events;
        this.orgScope = orgScope;
        this.clock = clock;
    }

    /** 组织分析员提交错误报告：{@code object_type}（entity / relation）、{@code object_id}、{@code description}。 */
    @Transactional
    public Map<String, Object> reportIssue(Map<String, Object> body) {
        BasiraContext ctx = ContextHolder.require();
        if (Orgs.isReserved(ctx.orgId())) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
        String type = Json.text(body, "object_type", 16, true);
        if (!type.equals("entity") && !type.equals("relation")) {
            throw Json.bad("object_type");
        }
        String objectId = Json.text(body, "object_id", 40, true);
        String desc = Json.text(body, "description", 4000, true);
        Map<String, Object> obj = type.equals("entity") ? data.entity(objectId) : data.relation(objectId);
        if (!Orgs.PUBLIC.equals(obj.get("org_id"))) {
            throw Json.bad("object_id");
        }
        String name = String.valueOf(obj.getOrDefault("label", obj.getOrDefault("type", objectId)));
        name = name.length() > 256 ? name.substring(0, 256) : name;
        String id = Ids.next("PGI");
        jdbc.queryForList("SELECT biz_report_public_issue(?, ?, ?, ?, ?, ?, ?, ?)", id, ctx.orgId(), ctx.actorId(), type, objectId, name,
                desc, Sql.ts(clock.instant()));
        String fname = name;
        // 事件属于 PUBLIC 组织（通知公共数据管理员），与报告行在同一事务中写入发件箱
        orgScope.run(Orgs.PUBLIC, () -> events.publish("biz.events", id, "biz.public-graph.issue-reported",
                Map.of("issue_id", id, "object_name", fname, "object_type", type, "object_id", objectId)));
        return Map.of("id", id, "status", "OPEN");
    }

    public List<Map<String, Object>> issues(String status) {
        requireCurator();
        return jdbc.query("SELECT * FROM biz_public_issue WHERE status = coalesce(?, status) ORDER BY created_at DESC LIMIT 200",
                (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    for (String c : List.of("id", "reporter_org", "reporter_id", "object_type", "object_id", "object_name", "description",
                            "status", "resolution", "handled_by")) {
                        m.put(c, rs.getString(c));
                    }
                    m.put("created_at", Sql.iso(rs, "created_at"));
                    m.put("updated_at", Sql.iso(rs, "updated_at"));
                    return m;
                }, status);
    }

    @Transactional
    public Map<String, Object> handleIssue(String id, Map<String, Object> body) {
        requireCurator();
        String status = Json.text(body, "status", 16, true);
        if (!status.equals("RESOLVED") && !status.equals("DISMISSED")) {
            throw Json.bad("status");
        }
        int n = jdbc.update("""
                UPDATE biz_public_issue SET status = ?, resolution = ?, handled_by = ?, updated_at = ? WHERE id = ? AND status = 'OPEN'""",
                status, Json.text(body, "resolution", 4000, true), ContextHolder.require().actorId(), Sql.ts(clock.instant()), id);
        if (n == 0) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.issue.state"));
        }
        return issues(null).stream().filter(m -> id.equals(m.get("id"))).findFirst().orElseThrow();
    }

    /** 合并公共实体（直接生效，不走审批）。 */
    public Map<String, Object> merge(String keepId, Map<String, Object> body, String idempotencyKey) {
        requireCurator();
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("merge_ids", Json.strings(body.get("merge_ids"), "merge_ids", 50, 40));
        in.put("expected_version", Json.expectedVersion(body));
        in.put("reason", Json.text(body, "reason", 500, true));
        return data.merge(keepId, in, idempotencyKey);
    }

    /** 并入该公共实体、尚未拆分的实体（拆分时选择）。 */
    public List<Map<String, Object>> merges(String keepId) {
        requireCurator();
        return data.merges(keepId);
    }

    /** 拆分错误合并的公共实体（直接生效，不走审批，与合并一致）。 */
    public Map<String, Object> split(String keepId, Map<String, Object> body, String idempotencyKey) {
        requireCurator();
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("merged_id", Json.text(body, "merged_id", 40, true));
        in.put("expected_version", Json.expectedVersion(body));
        in.put("reason", Json.text(body, "reason", 500, true));
        return data.split(keepId, in, idempotencyKey);
    }

    /** 否决或恢复公共关系（状态 denied ↔ system_discovered）。 */
    public Map<String, Object> setRelationState(String id, boolean deny, Map<String, Object> body, String idempotencyKey) {
        requireCurator();
        Map<String, Object> r = data.relation(id);
        if (deny == "denied".equals(r.get("state"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.relation.state"));
        }
        Map<String, Object> upd = new LinkedHashMap<>();
        upd.put("id", id);
        upd.put("expected_version", Json.expectedVersion(body));
        upd.put("state", deny ? "denied" : "system_discovered");
        return data.changes(Map.of("reason", Json.text(body, "reason", 500, true), "curated", true, "relations", List.of(upd)),
                idempotencyKey);
    }

    /** 按名称查找公共实体（管理台浏览公共图谱；公共数据管理员没有工作台读取权限）。只返回公共组织的实体。 */
    public List<Map<String, Object>> resolve(String name) {
        requireCurator();
        if (name == null || name.isBlank() || name.length() > 200) {
            throw Json.bad("names");
        }
        String key = com.basira.sdk.core.text.MatchKeys.nameKey(name);
        if (key == null) {
            return List.of();
        }
        // 公共组织身份读取本来只能看到公共数据；这里再按 org_id 过滤一次，防止组织数据经管理员接口泄露
        return data.resolve(List.of(key), List.of(), null).stream()
                .filter(h -> h.get("entity") instanceof Map<?, ?> e && Orgs.PUBLIC.equals(e.get("org_id"))).toList();
    }

    /** 公共实体列表（浏览用，q 模糊匹配）；只返回公共组织的实体。 */
    public Map<String, Object> entities(String q, String type, int offset, int limit) {
        requireCurator();
        if (q != null && q.length() > 200) {
            throw Json.bad("q");
        }
        Map<String, Object> page = new LinkedHashMap<>(data.entities(q, type, Orgs.PUBLIC, Math.max(0, offset), Math.max(1, Math.min(100, limit))));
        if (page.get("items") instanceof List<?> l) {
            page.put("items", l.stream().filter(o -> o instanceof Map<?, ?> m && Orgs.PUBLIC.equals(m.get("org_id"))).toList());
        }
        return page;
    }

    /** 公共图谱子图（以公共组织身份读取，只含公共对象）。 */
    public Map<String, Object> subgraph(Map<String, Object> body) {
        requireCurator();
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("seed_ids", Json.strings(body.get("seed_ids"), "seed_ids", 50, 40));
        in.put("depth", Math.max(1, Math.min(2, body.get("depth") instanceof Number n ? n.intValue() : 1)));
        in.put("max_nodes", Math.max(1, Math.min(300, body.get("max_nodes") instanceof Number n ? n.intValue() : 200)));
        Map<String, Object> g = new LinkedHashMap<>(data.subgraph(in));
        for (String k : List.of("nodes", "edges")) {
            if (g.get(k) instanceof List<?> l) {
                g.put(k, l.stream().filter(o -> o instanceof Map<?, ?> m && Orgs.PUBLIC.equals(m.get("org_id"))).toList());
            }
        }
        return g;
    }

    /** 公共实体的属性值（按来源）。 */
    public List<Map<String, Object>> propertyValueList(String entityId, boolean includeRetracted) {
        requireCurator();
        return data.propertyValues(entityId, includeRetracted);
    }

    /**
     * 公共实体的属性值：公共数据管理员人工录入（优先于模型抽取）或撤回某个值（如抽错的舰型）。
     * {@code values}: [{property, value, note?}]；{@code retract}: [{id, reason?}]；{@code reason} 必填。
     */
    public Map<String, Object> propertyValues(String entityId, Map<String, Object> body, String idempotencyKey) {
        requireCurator();
        List<Map<String, Object>> add = new java.util.ArrayList<>();
        if (body.get("values") instanceof List<?> vs) {
            for (Object o : vs) {
                if (!(o instanceof Map<?, ?> v) || !(v.get("property") instanceof String prop) || v.get("value") == null) {
                    throw Json.bad("values");
                }
                Map<String, Object> pv = new LinkedHashMap<>();
                pv.put("entity", Map.of("id", entityId));
                pv.put("property", prop);
                pv.put("value", v.get("value"));
                pv.put("kind", "manual");
                if (v.get("note") instanceof String note) {
                    pv.put("note", note);
                }
                add.add(pv);
            }
        }
        List<Map<String, Object>> retract = new java.util.ArrayList<>();
        if (body.get("retract") instanceof List<?> rs) {
            for (Object o : rs) {
                if (!(o instanceof Map<?, ?> r) || !(r.get("id") instanceof String rid)) {
                    throw Json.bad("retract");
                }
                Map<String, Object> rv = new LinkedHashMap<>();
                rv.put("id", rid);
                if (r.get("reason") instanceof String why) {
                    rv.put("reason", why);
                }
                retract.add(rv);
            }
        }
        if (add.isEmpty() && retract.isEmpty()) {
            throw Json.bad("values");
        }
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("reason", Json.text(body, "reason", 500, true));
        in.put("curated", true);
        in.put("property_values", add);
        in.put("retract_property_values", retract);
        return data.changes(in, idempotencyKey);
    }

    private static void requireCurator() {
        if (!Orgs.PUBLIC.equals(ContextHolder.require().orgId())) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED);
        }
    }
}
