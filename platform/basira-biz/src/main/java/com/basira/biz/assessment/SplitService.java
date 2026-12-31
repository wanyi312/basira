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
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 组织内拆分错误合并（评审 Z11）。与合并对称：候选层的实体直接拆分；可信层的实体走实体拆分审批（entity_split），
 * 通过后经异步队列调用数据服务拆分。合并之后新增到保留实体上的证据和关系不会自动拆回，拆分前在合并记录中显示其数量，
 * 拆分结果中列出，由拆分人处理。
 */
public class SplitService implements ApprovalHandler {

    public static final String BIZ_TYPE = "entity_split";

    private final DataClient data;
    private final ApprovalEngine approvals;
    private final Outbound outbound;

    public SplitService(DataClient data, ApprovalEngine approvals, Outbound outbound) {
        this.data = data;
        this.approvals = approvals;
        this.outbound = outbound;
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    /** 并入该实体、尚未拆分的实体（含合并时并入的别名、识别码，以及合并之后新增的证据、关系数量）。 */
    public List<Map<String, Object>> merges(String keepId) {
        data.entity(keepId); // 本组织可见才返回
        return data.merges(keepId);
    }

    /** {@code merged_id}、{@code reason}（必填）、{@code expected_version}（保留实体的版本）。 */
    public Map<String, Object> split(String keepId, Map<String, Object> body, String idempotencyKey) {
        String mergedId = Json.text(body, "merged_id", 40, true);
        String reason = Json.text(body, "reason", 500, true);
        int version = Json.expectedVersion(body);
        Map<String, Object> keep = data.entity(keepId);
        Map<String, Object> log = data.merges(keepId).stream().filter(m -> mergedId.equals(m.get("merged_id"))).findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.STATE, Msg.of("biz.split.not_merged", mergedId, keepId)));
        if (!"TRUSTED".equals(keep.get("tier"))) {
            Map<String, Object> in = new LinkedHashMap<>();
            in.put("merged_id", mergedId);
            in.put("expected_version", version);
            in.put("reason", reason);
            Map<String, Object> out = new LinkedHashMap<>(data.split(keepId, in, idempotencyKey));
            out.put("status", "SPLIT");
            return out;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("keep_id", keepId);
        payload.put("merged_id", mergedId);
        payload.put("reason", reason);
        payload.put("keep_label", keep.get("label"));
        payload.put("merged_label", log.get("merged_label"));
        payload.put("evidence_after", log.get("evidence_after"));
        payload.put("relations_after", log.get("relations_after"));
        Optional<String> ap = approvals.submit(new ApprovalEngine.Submission(BIZ_TYPE, (String) log.get("id"), version,
                "实体拆分：" + keep.get("label") + "（" + keepId + "）→ " + log.get("merged_label") + "（" + mergedId + "）", payload));
        if (ap.isEmpty()) {
            enqueue((String) log.get("id"), null, payload);
            return Map.of("status", "QUEUED", "id", keepId);
        }
        return Map.of("status", "PENDING_APPROVAL", "approval_id", ap.get(), "id", keepId);
    }

    private void enqueue(String logId, String approvalId, Map<String, Object> payload) {
        Map<String, Object> p = new LinkedHashMap<>(payload);
        p.put("approval_id", approvalId);
        outbound.enqueue("split", logId, p);
    }

    @Override
    public void onApproved(Context c) {
        enqueue(c.bizId(), c.approvalId(), c.payload());
    }

    @Override
    public void onRejected(Context c) {
        // 驳回：不拆分，合并记录保持不变
    }

    public Outbound.Task splitTask() {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "split";
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                Map<String, Object> e = data.entity((String) p.get("keep_id"));
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("merged_id", p.get("merged_id"));
                body.put("expected_version", e.get("version"));
                body.put("reason", p.get("reason"));
                if (p.get("approval_id") != null) {
                    body.put("approval_id", p.get("approval_id"));
                }
                data.split((String) p.get("keep_id"), body, "split:" + jobId);
            }

            @Override
            public void failed(String jobId, Map<String, Object> p, String error) {
                // 失败进入死信，由运维在管理台重试
            }
        };
    }
}
