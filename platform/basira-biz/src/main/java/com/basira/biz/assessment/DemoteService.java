package com.basira.biz.assessment;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.client.DataClient;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.outbound.Outbound;
import com.basira.biz.support.Json;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 可信对象降级（评审 Z31）：把已提升为可信的实体、关系，或已核实的结论降回候选层。降级必须经审核员审批（trust_demote，
 * 强制流程），通过后经异步队列调用数据服务降级；以该对象为依据的结论会标记“依据已动摇”。只降级指定的对象。
 */
public class DemoteService implements ApprovalHandler {

    public static final String BIZ_TYPE = "trust_demote";

    private final DataClient data;
    private final ApprovalEngine approvals;
    private final Outbound outbound;

    public DemoteService(DataClient data, ApprovalEngine approvals, Outbound outbound) {
        this.data = data;
        this.approvals = approvals;
        this.outbound = outbound;
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    private Map<String, Object> load(String type, String id) {
        return switch (type) {
            case "entity" -> data.entity(id);
            case "relation" -> data.relation(id);
            case "assessment" -> data.assessment(id);
            default -> throw Json.bad("type");
        };
    }

    private static boolean trusted(String type, Map<String, Object> o) {
        return "assessment".equals(type) ? "verified".equals(o.get("state")) : "TRUSTED".equals(o.get("tier"));
    }

    /** {@code POST /graph/{type}/{id}:demote}：{@code reason}（必填）、{@code expected_version}。 */
    public Map<String, Object> request(String type, String id, Map<String, Object> body) {
        String reason = Json.text(body, "reason", 500, true);
        int version = Json.expectedVersion(body);
        Map<String, Object> o = load(type, id);
        if (!trusted(type, o)) {
            throw new BasiraException(BizErrors.STATE, Msg.of("biz.demote.not_trusted", id));
        }
        if (((Number) o.get("version")).intValue() != version) {
            throw new BasiraException(BizErrors.VERSION_CONFLICT);
        }
        String label = String.valueOf(o.getOrDefault("label", o.getOrDefault("title", o.getOrDefault("relation_type", id))));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("type", type);
        payload.put("id", id);
        payload.put("label", label);
        payload.put("reason", reason);
        String approvalId = approvals.submit(new ApprovalEngine.Submission(BIZ_TYPE, id, version,
                "可信降级：" + label + "（" + id + "）", payload)).orElse(null);
        if (approvalId == null) {
            enqueue(id, null, payload); // 组织把流程设为不需要审批时（强制流程不会出现）
            return Map.of("status", "QUEUED", "id", id);
        }
        return Map.of("status", "PENDING_APPROVAL", "approval_id", approvalId, "id", id);
    }

    @Override
    public Map<String, Object> view(Context c) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("kind", "demote");
        v.put("type", c.payload().get("type"));
        v.put("id", c.payload().get("id"));
        v.put("label", c.payload().get("label"));
        v.put("reason", c.payload().get("reason"));
        try {
            Map<String, Object> o = load(String.valueOf(c.payload().get("type")), c.bizId());
            v.put("current_version", o.get("version"));
            v.put("submitted_version", c.bizVersion());
            v.put("still_trusted", trusted(String.valueOf(c.payload().get("type")), o));
        } catch (BasiraException e) {
            v.put("missing", true);
        }
        return v;
    }

    private void enqueue(String id, String approvalId, Map<String, Object> payload) {
        Map<String, Object> p = new LinkedHashMap<>(payload);
        p.put("approval_id", approvalId);
        outbound.enqueue("demote", id, p);
    }

    @Override
    public void onApproved(Context c) {
        enqueue(c.bizId(), c.approvalId(), c.payload());
    }

    @Override
    public void onRejected(Context c) {
        // 驳回：保持可信
    }

    public Outbound.Task demoteTask() {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "demote";
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                String type = (String) p.get("type");
                Map<String, Object> o = load(type, (String) p.get("id"));
                if (!trusted(type, o)) {
                    return; // 已经不是可信（重复执行或期间被其他操作改变）
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("type", type);
                body.put("id", p.get("id"));
                body.put("expected_version", o.get("version"));
                body.put("reason", p.get("reason"));
                if (p.get("approval_id") != null) {
                    body.put("approval_id", p.get("approval_id"));
                }
                data.demote(body, "demote:" + jobId);
            }

            @Override
            public void failed(String jobId, Map<String, Object> p, String error) {
                // 失败进入死信，由运维在管理台重试
            }
        };
    }
}
