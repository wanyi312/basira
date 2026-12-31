package com.basira.biz.assessment;

import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.approval.ApprovalHandler;
import com.basira.biz.client.DataClient;
import com.basira.biz.outbound.Outbound;
import com.basira.biz.report.ReportService;
import com.basira.biz.support.Json;
import com.basira.sdk.context.ContextHolder;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 纠正素材的密级、语种（评审 Z04、Z17 密级变更部分，阶段 1 第 1-3 项）。升密、改语种立即生效；降密走“素材降密”审批
 * （asset_declassify），通过后经异步队列由数据服务写入，纠正记录中带审批单号。
 */
public class AssetCorrectionService implements ApprovalHandler {

    public static final String BIZ_TYPE = "asset_declassify";
    public static final String CORRECT = "biz.asset:correct";

    private final DataClient data;
    private final ApprovalEngine approvals;
    private final Outbound outbound;

    public AssetCorrectionService(DataClient data, ApprovalEngine approvals, Outbound outbound) {
        this.data = data;
        this.approvals = approvals;
        this.outbound = outbound;
    }

    @Override
    public String bizType() {
        return BIZ_TYPE;
    }

    public Map<String, Object> provenance(String assetId) {
        return data.assetProvenance(assetId);
    }

    /** {@code classification}、{@code language}（至少一项）、{@code reason}（必填）。 */
    public Map<String, Object> correct(String assetId, Map<String, Object> body, String idempotencyKey) {
        String reason = Json.text(body, "reason", 500, true);
        String classification = Json.text(body, "classification", 16, false);
        String language = Json.text(body, "language", 8, false);
        List<String> levels = ReportService.CLASSIFICATIONS;
        if (classification == null && language == null) {
            throw Json.bad("classification");
        }
        if (classification != null && !levels.contains(classification)) {
            throw Json.bad("classification");
        }
        if (language != null && !language.matches("[a-z]{2,3}")) {
            throw Json.bad("language");
        }
        Map<String, Object> asset = data.asset(assetId);
        String current = (String) asset.get("classification");
        String actor = ContextHolder.require().actorId();
        boolean lower = classification != null && levels.indexOf(classification) < levels.indexOf(current);
        if (!lower) {
            Map<String, Object> in = new LinkedHashMap<>();
            in.put("classification", classification);
            in.put("language", language);
            in.put("reason", reason);
            in.put("actor_id", actor);
            Map<String, Object> out = new LinkedHashMap<>(data.correctAsset(assetId, in, idempotencyKey));
            out.put("status", "DONE");
            return out;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("asset_id", assetId);
        payload.put("from", current);
        payload.put("classification", classification);
        payload.put("language", language);
        payload.put("reason", reason);
        payload.put("requested_by", actor);
        payload.put("title", asset.get("title"));
        int version = asset.get("version") instanceof Number n ? n.intValue() : 1;
        Optional<String> ap = approvals.submit(new ApprovalEngine.Submission(BIZ_TYPE, assetId, version,
                "素材降密：" + asset.get("title") + "（" + current + " → " + classification + "）", payload));
        if (ap.isEmpty()) {
            outbound.enqueue("asset-correct", assetId, payload);
            return Map.of("status", "QUEUED", "id", assetId);
        }
        return Map.of("status", "PENDING_APPROVAL", "approval_id", ap.get(), "id", assetId);
    }

    @Override
    public void onApproved(Context c) {
        Map<String, Object> p = new LinkedHashMap<>(c.payload());
        p.put("approval_id", c.approvalId());
        p.put("approved_by", c.actorId());
        outbound.enqueue("asset-correct", c.bizId(), p);
    }

    @Override
    public void onRejected(Context c) {
        // 驳回：密级不变
    }

    public Outbound.Task correctTask() {
        return new Outbound.Task() {
            @Override
            public String kind() {
                return "asset-correct";
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                Map<String, Object> in = new LinkedHashMap<>();
                in.put("classification", p.get("classification"));
                in.put("language", p.get("language"));
                in.put("reason", p.get("reason"));
                in.put("actor_id", p.get("requested_by"));
                in.put("approval_id", p.get("approval_id"));
                data.correctAsset((String) p.get("asset_id"), in, "asset-correct:" + jobId);
            }
        };
    }
}
