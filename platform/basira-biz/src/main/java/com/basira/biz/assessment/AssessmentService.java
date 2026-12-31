package com.basira.biz.assessment;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.client.DataClient;
import com.basira.biz.config.BizProperties;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.outbound.Outbound;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 研判结论（5.1）与提升为可信（5.2）。结论本身保存在数据/知识服务；本服务负责“确认为已核实”的审批、
 * 审批通过后经异步队列调用 {@code /graph/promote}，以及“依据已变化”“提升中”标记。
 * 关系确认（单条关系提升为可信）也在这里。
 */
public class AssessmentService {

    /** 新建研判结论时，请求未带原因所用的默认原因。 */
    public static final String CREATE_REASON = "新建研判结论";

    public static final String EDIT = "biz.assessment:edit";
    public static final String SUBMIT = "biz.assessment:submit";
    public static final String VERIFY = "assessment_verify";
    public static final String RELATION_VERIFY = "relation_verify";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final DataClient data;
    private final ApprovalEngine approvals;
    private final Outbound outbound;
    private final BizProperties props;
    private final Clock clock;

    public AssessmentService(JdbcTemplate jdbc, TransactionTemplate tx, DataClient data, ApprovalEngine approvals, Outbound outbound,
                             BizProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.data = data;
        this.approvals = approvals;
        this.outbound = outbound;
        this.props = props;
        this.clock = clock;
    }

    public Map<String, Object> create(Map<String, Object> body, String idempotencyKey) {
        Map<String, Object> in = new LinkedHashMap<>(body);
        in.put("author_id", ContextHolder.require().actorId());
        in.putIfAbsent("state", "pending_confirmation");
        // 数据服务要求每次写入带原因；新建表单不填原因，这里给出默认原因。
        if (!(in.get("reason") instanceof String r) || r.isBlank()) {
            in.put("reason", CREATE_REASON);
        }
        if (in.get("valid_until") == null) {
            in.put("valid_until", clock.instant().plus(props.getAssessmentValidity()).toString());
        }
        if ("verified".equals(in.get("state"))) {
            throw Json.bad("state");
        }
        return data.createAssessment(in, idempotencyKey);
    }

    public Map<String, Object> update(String id, Map<String, Object> body, String idempotencyKey) {
        if (approvals.pending(VERIFY, id).isPresent()) {
            throw new BasiraException(BizErrors.LOCKED);
        }
        if ("verified".equals(body.get("state"))) {
            throw Json.bad("state");
        }
        return data.updateAssessment(id, body, idempotencyKey);
    }

    public List<Map<String, Object>> list(String q) {
        return data.assessments(q, null, null);
    }

    /** 可按可能性、置信度过滤（取值由数据服务校验，{@code confidence=unknown} 为未填）。 */
    public List<Map<String, Object>> list(String q, String likelihood, String confidence) {
        return data.assessments(q, likelihood, confidence);
    }

    public Map<String, Object> get(String id) {
        Map<String, Object> a = new LinkedHashMap<>(data.assessment(id));
        // 数据服务按指纹对比出的逐个对象变化（评审 Z33），保留下来；basis_changed 下面改为本服务的复核标记
        a.put("basis_diff", a.getOrDefault("basis_changed", List.of()));
        jdbc.query("SELECT basis_changed, changed_objects, promoting FROM biz_assessment_flag WHERE assessment_id = ?", rs -> {
            a.put("basis_changed", rs.getBoolean("basis_changed"));
            a.put("promoting", rs.getBoolean("promoting"));
            a.put("changed_objects", Sql.map(rs, "changed_objects"));
        }, id);
        a.putIfAbsent("basis_changed", false);
        a.putIfAbsent("promoting", false);
        a.put("pending_approval", approvals.pending(VERIFY, id).orElse(null));
        return a;
    }

    /** 提交“确认为已核实”的审批。结论须为分析员已确认状态，审批期间结论被锁定。 */
    @Transactional
    public Map<String, Object> submit(String id, Map<String, Object> body) {
        Map<String, Object> a = data.assessment(id);
        int expected = Json.expectedVersion(body);
        if (((Number) a.get("version")).intValue() != expected) {
            throw new BasiraException(BizErrors.VERSION_CONFLICT);
        }
        if (!"analyst_confirmed".equals(a.get("state"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.assessment.state", a.get("state")));
        }
        // 提交时冻结依据（评审 R5-P07，1-10 遗留）：依据已动摇的结论要先复核依据；审批按提交时的依据进行
        if (Boolean.TRUE.equals(a.get("basis_shaken"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.assessment.basis-shaken"));
        }
        Optional<String> ap = approvals.submit(new ApprovalEngine.Submission(VERIFY, id, expected, "研判结论：" + a.get("title"),
                Map.of("expected_version", expected)));
        if (ap.isEmpty()) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.approval.required"));
        }
        return Map.of("approval_id", ap.get());
    }

    /** 依据变化标记已阅。 */
    @Transactional
    /**
     * 复核依据（评审 Z33）：{@code reason} 必填，{@code decision} 为 KEEP（维持结论）或 REVISE（将修改结论）。
     * 依据快照更新为当前状态，原因写入结论的版本记录；提示清除。要撤销结论请走撤销操作。
     */
    public Map<String, Object> acknowledgeBasis(String id, Map<String, Object> body, String idempotencyKey) {
        String reason = Json.text(body, "reason", 500, true);
        String decision = Json.text(body, "decision", 16, false);
        decision = decision == null ? "KEEP" : decision;
        if (!List.of("KEEP", "REVISE").contains(decision)) {
            throw Json.bad("decision");
        }
        String label = "KEEP".equals(decision) ? "维持" : "将修改";
        Map<String, Object> out = data.rebaselineAssessment(id, Map.of("reason", label + "：" + reason + "（"
                + ContextHolder.require().actorId() + "）"), idempotencyKey);
        jdbc.update("UPDATE biz_assessment_flag SET basis_changed = false, changed_objects = NULL, updated_at = ? WHERE assessment_id = ?",
                Sql.ts(clock.instant()), id);
        Map<String, Object> r = new LinkedHashMap<>(out);
        r.put("decision", decision);
        return r;
    }

    /** 数据/知识服务发出的 {@code data.assessment.basis-changed}（在结论所属组织的事务中）。 */
    @SuppressWarnings("unchecked")
    public void basisChanged(String id, Object changedObjects) {
        // 变化的对象累加（同一对象取最新的一条），复核后才清空（评审 R5-P07：之前每次覆盖）
        Map<String, Map<String, Object>> merged = new LinkedHashMap<>();
        jdbc.query("SELECT changed_objects FROM biz_assessment_flag WHERE assessment_id = ? AND basis_changed", rs -> {
            Object prev = Sql.map(rs, "changed_objects").get("objects");
            if (prev instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> m) {
                        merged.put(String.valueOf(m.get("object_id")), (Map<String, Object>) m);
                    }
                }
            }
        }, id);
        if (changedObjects instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m) {
                    merged.put(String.valueOf(m.get("object_id")), (Map<String, Object>) m);
                }
            }
        }
        boolean shaken = merged.values().stream().anyMatch(m -> "shaken".equals(m.get("kind")));
        jdbc.update("""
                INSERT INTO biz_assessment_flag (org_id, assessment_id, basis_changed, changed_objects, updated_at) VALUES (?, ?, true, ?, ?)
                ON CONFLICT (org_id, assessment_id) DO UPDATE SET basis_changed = true, changed_objects = EXCLUDED.changed_objects,
                  updated_at = EXCLUDED.updated_at""", ContextHolder.require().orgId(), id,
                Sql.jsonb(Map.of("objects", new ArrayList<>(merged.values()), "shaken", shaken)), Sql.ts(clock.instant()));
    }

    /** 关系确认：单条关系连同两端仍为候选的实体提升为可信（必须审批）。 */
    @Transactional
    public Map<String, Object> verifyRelation(String id, Map<String, Object> body) {
        Map<String, Object> r = data.relation(id);
        int expected = Json.expectedVersion(body);
        if (((Number) r.get("version")).intValue() != expected) {
            throw new BasiraException(BizErrors.VERSION_CONFLICT);
        }
        if ("TRUSTED".equals(r.get("tier")) || !ContextHolder.require().orgId().equals(r.get("org_id"))) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.relation.state"));
        }
        Optional<String> ap = approvals.submit(new ApprovalEngine.Submission(RELATION_VERIFY, id, expected,
                "关系确认：" + r.get("type") + " " + id, Map.of("expected_version", expected,
                        "reason", Json.text(body, "reason", 500, false) == null ? "关系确认" : Json.text(body, "reason", 500, false))));
        if (ap.isEmpty()) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.approval.required"));
        }
        return Map.of("approval_id", ap.get());
    }

    /** 结论确认审批的回调。 */
    public ApprovalHandler verifyHandler() {
        return new ApprovalHandler() {
            @Override
            public String bizType() {
                return VERIFY;
            }

            /** 提交后依据动摇（证据作废、关系被否定等）：不能按提交时的依据通过，审批人应退回，作者复核依据后重新提交。 */
            @Override
            public void beforeApprove(Context c) {
                Map<String, Object> a = data.assessment(c.bizId());
                if (Boolean.TRUE.equals(a.get("basis_shaken"))) {
                    throw new BasiraException(BizErrors.STATE, Msg.of("biz.assessment.basis-shaken-review"));
                }
            }

            /** 审批人看到的结论（审批即知悉）：陈述、结构化字段；依据由逐条勾选的列表展示。 */
            @Override
            public Map<String, Object> view(Context c) {
                Map<String, Object> a = data.assessment(c.bizId());
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("kind", "assessment");
                out.put("id", c.bizId());
                for (String k : List.of("title", "statement", "state", "likelihood", "confidence", "confidence_rationale", "alternatives",
                        "gaps", "version", "basis_shaken")) {
                    out.put(k, a.get(k));
                }
                out.put("submitted_version", c.payload().get("expected_version"));
                return out;
            }

            /**
             * 结论审批逐条勾选要提升为可信的依据（决策 2 方案 C）：默认不提升任何依据，审批人勾选的才提升。
             * 只能勾选本结论依据中的本组织对象；关系须印证强度达到 mid 及以上，或者写明核实理由；实体须写明理由。
             */
            @Override
            @SuppressWarnings("unchecked")
            public Map<String, Object> decide(Context c, Map<String, Object> decision) {
                Map<String, Object> a = data.assessment(c.bizId());
                java.util.Set<String> basis = new java.util.HashSet<>();
                for (Object o : (List<?>) a.getOrDefault("basis", List.of())) {
                    Map<?, ?> ref = (Map<?, ?>) o;
                    basis.add(ref.get("type") + ":" + ref.get("id"));
                }
                List<Map<String, Object>> picked = new java.util.ArrayList<>();
                for (Map<String, Object> p : Json.maps(decision.getOrDefault("promote", List.of()), "decision.promote")) {
                    String type = Json.text(p, "type", 16, true);
                    String id = Json.text(p, "id", 40, true);
                    String reason = Json.text(p, "reason", 500, false);
                    boolean hasReason = reason != null && reason.strip().length() >= 4;
                    if (!basis.contains(type + ":" + id) || !List.of("relation", "entity").contains(type)) {
                        throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.assessment.promote-not-basis", id));
                    }
                    Map<String, Object> obj = "relation".equals(type) ? data.relation(id) : data.entity(id);
                    if (!c.orgId().equals(obj.get("org_id")) || "TRUSTED".equals(obj.get("tier"))) {
                        continue; // 公共对象没有可信层；已可信的不用再提升
                    }
                    boolean corroborated = "relation".equals(type) && List.of("mid", "strong").contains(obj.get("corroboration_strength"));
                    if (!corroborated && !hasReason) {
                        throw new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.assessment.promote-needs-reason", id));
                    }
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("type", type);
                    m.put("id", id);
                    m.put("expected_version", obj.get("version"));
                    if (hasReason) {
                        m.put("reason", reason.strip());
                    }
                    picked.add(m);
                }
                return Map.of("promote", picked);
            }

            @Override
            @SuppressWarnings("unchecked")
            public void onApproved(Context c) {
                jdbc.update("""
                        INSERT INTO biz_assessment_flag (org_id, assessment_id, promoting, updated_at) VALUES (?, ?, true, ?)
                        ON CONFLICT (org_id, assessment_id) DO UPDATE SET promoting = true, updated_at = EXCLUDED.updated_at""",
                        c.orgId(), c.bizId(), Sql.ts(clock.instant()));
                // 结论本身记为已采纳；依据只提升审批人勾选的（决策 2 方案 C，默认不提升）
                List<Map<String, Object>> picked = c.payload().get("decision") instanceof Map<?, ?> d && d.get("promote") instanceof List<?> l
                        ? (List<Map<String, Object>>) l : List.of();
                List<Map<String, Object>> relations = new java.util.ArrayList<>();
                List<Map<String, Object>> entities = new java.util.ArrayList<>();
                for (Map<String, Object> p : picked) {
                    Map<String, Object> ref = Map.of("id", p.get("id"), "expected_version", p.get("expected_version"));
                    ("relation".equals(p.get("type")) ? relations : entities).add(ref);
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("approval_id", c.approvalId());
                body.put("reason", "研判结论确认审批通过");
                body.put("assessments", List.of(Map.of("id", c.bizId(), "expected_version", c.payload().get("expected_version"))));
                body.put("include_basis", false);
                body.put("relations", relations);
                body.put("entities", entities);
                body.put("flag_assessment", c.bizId());
                outbound.enqueue("promote", c.bizId(), body);
            }

            @Override
            public void onRejected(Context c) {
            }
        };
    }

    public ApprovalHandler relationHandler() {
        return new ApprovalHandler() {
            @Override
            public String bizType() {
                return RELATION_VERIFY;
            }

            @Override
            public void onApproved(Context c) {
                outbound.enqueue("promote", c.bizId(), Map.of("approval_id", c.approvalId(),
                        "reason", String.valueOf(c.payload().getOrDefault("reason", "关系确认")),
                        "relations", List.of(Map.of("id", c.bizId(), "expected_version", c.payload().get("expected_version")))));
            }

            @Override
            public void onRejected(Context c) {
            }
        };
    }

    /** 异步提升（审批已通过；失败时按队列策略重试）。 */
    public Outbound.Task promoteTask() {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "promote";
            }

            @Override
            public void execute(String jobId, Map<String, Object> payload) {
                Map<String, Object> body = new LinkedHashMap<>(payload);
                body.remove("flag_assessment");
                data.promote(body, "promote:" + jobId);
            }

            @Override
            public void done(String jobId, Map<String, Object> payload) {
                clear(payload);
            }

            @Override
            public void failed(String jobId, Map<String, Object> payload, String error) {
                clear(payload);
            }

            private void clear(Map<String, Object> payload) {
                if (payload.get("flag_assessment") != null) {
                    jdbc.update("UPDATE biz_assessment_flag SET promoting = false, updated_at = ? WHERE assessment_id = ?",
                            Sql.ts(clock.instant()), payload.get("flag_assessment"));
                }
            }
        };
    }
}
