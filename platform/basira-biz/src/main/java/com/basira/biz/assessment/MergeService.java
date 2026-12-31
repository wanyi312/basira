package com.basira.biz.assessment;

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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 合并建议（2.4）。{@code MERGE}：接受后走实体合并审批（entity_merge），通过后经异步队列调用数据服务合并；
 * {@code PUBLIC_LINK}：接受后直接把组织实体关联到所选的公共实体（不改变可信状态，不需要审批）。
 */
public class MergeService implements ApprovalHandler {

    public static final String SUBMIT = "biz.merge:submit";
    public static final String BIZ_TYPE = "entity_merge";

    private final JdbcTemplate jdbc;
    private final DataClient data;
    private final ApprovalEngine approvals;
    private final Outbound outbound;
    private final Clock clock;
    private com.basira.biz.ontology.OntologyService ontology;

    /** 人工合并一次最多合并的实体数（保留实体之外）。 */
    static final int MAX_MANUAL_MERGE = 5;

    public MergeService(JdbcTemplate jdbc, DataClient data, ApprovalEngine approvals, Outbound outbound, Clock clock) {
        this.jdbc = jdbc;
        this.data = data;
        this.approvals = approvals;
        this.outbound = outbound;
        this.clock = clock;
    }

    public void setOntology(com.basira.biz.ontology.OntologyService ontology) {
        this.ontology = ontology;
    }

    /**
     * 人工发起合并（doc/实体手工合并设计.md）：分析员判断几个实体是同一目标（如同一人的多个化名）。
     * 生成人工合并建议并立即提交实体合并审批，之后与系统建议走同一流程。
     */
    @Transactional
    public Map<String, Object> propose(Map<String, Object> body) {
        String keep = Json.text(body, "keep_id", 40, true);
        List<String> merge = Json.strings(body.get("merge_ids"), "merge_ids", MAX_MANUAL_MERGE, 40);
        String note = Json.text(body, "reason", 1000, true);
        if (merge.isEmpty() || merge.contains(keep) || new java.util.HashSet<>(merge).size() != merge.size()) {
            throw Json.bad("merge_ids");
        }
        String org = ContextHolder.require().orgId();
        Map<String, Object> keepEntity = entityFor(keep, org, "keep_id");
        String keepType = String.valueOf(keepEntity.get("type"));
        for (String m : merge) {
            String t = String.valueOf(entityFor(m, org, "merge_ids").get("type"));
            if (ontology != null && !ontology.current().isA(keepType, t) && !ontology.current().isA(t, keepType)) {
                throw new BasiraException(BizErrors.STATE, Msg.of("biz.merge.type", t, keepType));
            }
        }
        List<String> all = new ArrayList<>();
        all.add(keep);
        all.addAll(merge);
        List<String> open = jdbc.queryForList("""
                SELECT id FROM biz_merge_suggestion WHERE kind = 'MERGE' AND status IN ('OPEN', 'PENDING_APPROVAL')
                  AND (entity_id = ANY (?) OR candidate_ids && ?::varchar[]) ORDER BY created_at LIMIT 1""",
                String.class, Sql.array(all), Sql.array(all));
        if (!open.isEmpty()) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.merge.open", open.get(0)));
        }
        // 以前被拒绝过的同组实体：人工合并允许再提，记下旧建议供审批人参考
        List<String> rejected = jdbc.queryForList("""
                SELECT id FROM biz_merge_suggestion WHERE kind = 'MERGE' AND status = 'REJECTED'
                  AND (entity_id = ANY (?) OR candidate_ids && ?::varchar[])
                  AND (SELECT count(*) FROM unnest(array_append(candidate_ids, entity_id)) x WHERE x = ANY (?)) >= 2
                ORDER BY created_at DESC LIMIT 10""", String.class, Sql.array(all), Sql.array(all), Sql.array(all));
        Map<String, Object> reason = new LinkedHashMap<>();
        reason.put("manual", true);
        reason.put("note", note);
        reason.put("proposed_by", ContextHolder.require().actorId());
        if (!rejected.isEmpty()) {
            reason.put("previously_rejected", rejected);
        }
        String id = com.basira.sdk.core.id.Ids.next("MSG");
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO biz_merge_suggestion (id, org_id, kind, entity_id, candidate_ids, reason, status, created_at, updated_at)
                VALUES (?, ?, 'MERGE', ?, ?, ?, 'OPEN', ?, ?)""", id, org, keep, Sql.array(merge), Sql.jsonb(reason), Sql.ts(now), Sql.ts(now));
        return accept(id, Map.of("keep_id", keep, "merge_ids", merge));
    }

    /** 本组织、未被合并的实体；看不到或不存在按参数错误处理。 */
    private Map<String, Object> entityFor(String id, String org, String field) {
        Map<String, Object> e;
        try {
            e = data.entity(id);
        } catch (DataClient.Rejected ex) {
            throw Json.bad(field);
        }
        if (e == null || !org.equals(e.get("org_id"))) {
            throw Json.bad(field);
        }
        if (e.get("merged_into") != null) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.merge.merged", id));
        }
        return e;
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    public List<Map<String, Object>> list(String status) {
        return jdbc.query("SELECT * FROM biz_merge_suggestion WHERE status = coalesce(?, status) ORDER BY created_at DESC LIMIT 200",
                (rs, i) -> row(rs), status);
    }

    private Map<String, Object> get(String id) {
        return jdbc.query("SELECT * FROM biz_merge_suggestion WHERE id = ? FOR UPDATE", (rs, i) -> row(rs), id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
    }

    /**
     * 接受。MERGE：{@code keep_id}（保留的实体）、{@code merge_ids}（被合并的实体，默认为建议中的其余实体）；
     * PUBLIC_LINK：{@code public_entity_id}（候选之一）。
     */
    @Transactional
    @SuppressWarnings("unchecked")
    public Map<String, Object> accept(String id, Map<String, Object> body) {
        Map<String, Object> s = get(id);
        if (!"OPEN".equals(s.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.merge.state", s.get("status")));
        }
        List<String> all = new ArrayList<>();
        all.add((String) s.get("entity_id"));
        all.addAll((List<String>) s.get("candidate_ids"));
        Instant now = clock.instant();
        if ("PUBLIC_LINK".equals(s.get("kind"))) {
            String pub = Json.text(body, "public_entity_id", 40, true);
            if (!all.contains(pub) || pub.equals(s.get("entity_id"))) {
                throw Json.bad("public_entity_id");
            }
            outbound.enqueue("link", id, Map.of("entity_id", s.get("entity_id"), "public_entity_id", pub, "suggestion_id", id));
            jdbc.update("UPDATE biz_merge_suggestion SET status = 'ACCEPTED', handled_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
                    ContextHolder.require().actorId(), Sql.ts(now), id);
            return get(id);
        }
        String keep = Json.text(body, "keep_id", 40, true);
        List<String> merge = body.get("merge_ids") == null ? all.stream().filter(x -> !x.equals(keep)).toList()
                : Json.strings(body.get("merge_ids"), "merge_ids", 50, 40);
        if (!all.contains(keep) || merge.isEmpty() || merge.contains(keep) || !all.containsAll(merge)) {
            throw Json.bad("merge_ids");
        }
        int keepVersion = ((Number) data.entity(keep).get("version")).intValue();
        Optional<String> ap = approvals.submit(new ApprovalEngine.Submission(BIZ_TYPE, id, ((Number) s.get("version")).intValue(),
                "实体合并：" + keep + " ← " + merge, Map.of("keep_id", keep, "merge_ids", merge, "expected_version", keepVersion)));
        if (ap.isPresent()) {
            jdbc.update("UPDATE biz_merge_suggestion SET status = 'PENDING_APPROVAL', updated_at = ?, version = version + 1 WHERE id = ?",
                    Sql.ts(now), id);
        } else {
            enqueueMerge(id, null, keep, merge, keepVersion);
            jdbc.update("UPDATE biz_merge_suggestion SET status = 'ACCEPTED', handled_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
                    ContextHolder.require().actorId(), Sql.ts(now), id);
        }
        return get(id);
    }

    @Transactional
    public Map<String, Object> reject(String id, Map<String, Object> body) {
        Map<String, Object> s = get(id);
        if (!"OPEN".equals(s.get("status"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.merge.state", s.get("status")));
        }
        jdbc.update("""
                UPDATE biz_merge_suggestion SET status = 'REJECTED', handled_by = ?, reason = reason || ?, updated_at = ?, version = version + 1
                WHERE id = ?""", ContextHolder.require().actorId(), Sql.jsonb(Map.of("rejected", Json.text(body, "reason", 500, true))),
                Sql.ts(clock.instant()), id);
        return get(id);
    }

    private void enqueueMerge(String suggestionId, String approvalId, String keep, List<String> merge, int version) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("keep_id", keep);
        p.put("merge_ids", merge);
        p.put("expected_version", version);
        p.put("approval_id", approvalId);
        p.put("suggestion_id", suggestionId);
        outbound.enqueue("merge", suggestionId, p);
    }

    @Override
    @SuppressWarnings("unchecked")
    public void onApproved(Context c) {
        enqueueMerge(c.bizId(), c.approvalId(), (String) c.payload().get("keep_id"), (List<String>) c.payload().get("merge_ids"),
                ((Number) c.payload().get("expected_version")).intValue());
        // 处理人记最后一位审批人（业务设计 §7.5），不是提交人（评审 R4-D05）
        jdbc.update("UPDATE biz_merge_suggestion SET status = 'ACCEPTED', handled_by = ?, updated_at = ?, version = version + 1 WHERE id = ?",
                c.actorId(), Sql.ts(clock.instant()), c.bizId());
    }

    @Override
    public void onRejected(Context c) {
        jdbc.update("UPDATE biz_merge_suggestion SET status = 'OPEN', updated_at = ?, version = version + 1 WHERE id = ?",
                Sql.ts(clock.instant()), c.bizId());
    }

    public Outbound.Task mergeTask() {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "merge";
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("merge_ids", p.get("merge_ids"));
                body.put("expected_version", p.get("expected_version"));
                body.put("reason", "合并建议 " + p.get("suggestion_id"));
                if (p.get("approval_id") != null) {
                    body.put("approval_id", p.get("approval_id"));
                }
                data.merge((String) p.get("keep_id"), body, "merge:" + jobId);
            }

            @Override
            public void failed(String jobId, Map<String, Object> p, String error) {
                jdbc.update("UPDATE biz_merge_suggestion SET status = 'OPEN', reason = reason || ?, updated_at = ?, version = version + 1 WHERE id = ?",
                        Sql.jsonb(Map.of("merge_failed", error == null ? "" : error)), Sql.ts(clock.instant()), p.get("suggestion_id"));
            }
        };
    }

    public Outbound.Task linkTask() {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "link";
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                Map<String, Object> e = data.entity((String) p.get("entity_id"));
                Map<String, Object> upd = new LinkedHashMap<>();
                upd.put("id", p.get("entity_id"));
                upd.put("expected_version", e.get("version"));
                upd.put("public_entity_id", p.get("public_entity_id"));
                data.changes(Map.of("reason", "关联公共实体（建议 " + p.get("suggestion_id") + "）", "entities", List.of(upd)),
                        "link:" + jobId);
            }

            @Override
            public void failed(String jobId, Map<String, Object> p, String error) {
                jdbc.update("UPDATE biz_merge_suggestion SET status = 'OPEN', updated_at = ?, version = version + 1 WHERE id = ?",
                        Sql.ts(clock.instant()), p.get("suggestion_id"));
            }
        };
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("kind", rs.getString("kind"));
        m.put("entity_id", rs.getString("entity_id"));
        m.put("candidate_ids", Sql.strings(rs, "candidate_ids"));
        m.put("reason", Sql.map(rs, "reason"));
        m.put("status", rs.getString("status"));
        m.put("asset_id", rs.getString("asset_id"));
        m.put("handled_by", rs.getString("handled_by"));
        m.put("created_at", Sql.iso(rs, "created_at"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        m.put("version", rs.getInt("version"));
        return m;
    }
}
