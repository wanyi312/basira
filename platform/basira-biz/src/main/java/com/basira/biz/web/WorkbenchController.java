package com.basira.biz.web;

import com.basira.biz.alert.AlertService;
import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.client.DataClient;
import com.basira.biz.client.UserForwarder;
import com.basira.biz.config.BizProperties;
import com.basira.biz.fusion.FusionService;
import com.basira.biz.watch.WatchlistService;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.security.RequirePermission;
import com.basira.sdk.web.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工作台（第 8 章）：态势总览（部分降级）、融合任务；图谱、素材、检索的读请求以用户本人的令牌转发给数据/知识服务，
 * 由数据/知识服务按用户身份检查权限、隔离组织。
 */
@RestController
public class WorkbenchController {

    private static final Duration FORWARD_TIMEOUT = Duration.ofSeconds(15);

    private final AlertService alerts;
    private final ApprovalEngine approvals;
    private final FusionService fusion;
    private final WatchlistService watchlists;
    private final DataClient data;
    private final UserForwarder forwarder;
    private final BizProperties props;

    private final com.basira.biz.assessment.AssetCorrectionService corrections;

    public WorkbenchController(AlertService alerts, ApprovalEngine approvals, FusionService fusion, WatchlistService watchlists,
                               DataClient data, UserForwarder forwarder, BizProperties props,
                               com.basira.biz.assessment.AssetCorrectionService corrections) {
        this.corrections = corrections;
        this.alerts = alerts;
        this.approvals = approvals;
        this.fusion = fusion;
        this.watchlists = watchlists;
        this.data = data;
        this.forwarder = forwarder;
        this.props = props;
    }

    /**
     * 态势总览：未关闭告警按级别计数、近期高风险告警、待办数量、近期融合情况（本服务数据），以及关注实体的当前状态
     * （数据/知识服务）。下游超时或出错时返回其余部分，{@code partial: true} 并列出缺失的部分。
     */
    @RequirePermission("biz.workbench:read")
    @GetMapping("/overview")
    @SuppressWarnings("unchecked")
    public ApiResponse<Map<String, Object>> overview() {
        Map<String, Object> out = new LinkedHashMap<>();
        List<String> missing = new ArrayList<>();
        out.put("alerts_open", alerts.stats());
        List<Map<String, Object>> high = new ArrayList<>(alerts.list("NEW", "critical", 10));
        high.addAll(alerts.list("NEW", "high", 10));
        out.put("recent_high_alerts", high);
        boolean canAct = ContextHolder.require().hasPermission(ApprovalEngine.ACT);
        out.put("todo_count", canAct ? approvals.todo().size() : 0);
        out.put("recent_fusion", fusion.tasks(null, 10));
        // 关注实体（下游），总时间不超过聚合超时
        long deadline = System.nanoTime() + props.getAggregateTimeout().toNanos();
        List<Map<String, Object>> watched = new ArrayList<>();
        try {
            outer:
            for (Map<String, Object> wl : watchlists.list()) {
                if (!"ACTIVE".equals(wl.get("status"))) {
                    continue;
                }
                for (Map<String, Object> it : (List<Map<String, Object>>) wl.get("items")) {
                    if (!"ENTITY".equals(it.get("kind"))) {
                        continue;
                    }
                    if (watched.size() >= 20 || System.nanoTime() > deadline) {
                        if (System.nanoTime() > deadline) {
                            missing.add("watched_entities");
                        }
                        break outer;
                    }
                    Map<String, Object> e = data.entity((String) it.get("value"));
                    Map<String, Object> w = new LinkedHashMap<>();
                    for (String k : List.of("id", "type", "label", "state", "tier", "version")) {
                        w.put(k, e.get(k));
                    }
                    watched.add(w);
                }
            }
        } catch (RuntimeException e) {
            missing.add("watched_entities");
        }
        out.put("watched_entities", watched);
        // 告警流、重点目标、工作队列（第 8 章，参照演示系统的态势总览）
        List<Map<String, Object>> feed = alerts.feed(props.getOverviewFeedLimit());
        out.put("feed", feed);
        out.put("targets", targets(feed));
        out.put("work_queue", canAct ? approvals.todo().stream().limit(30).map(t -> {
            Map<String, Object> w = new LinkedHashMap<>();
            for (String k : List.of("task_id", "approval_id", "biz_type", "biz_id", "title", "node_name", "submitter_name", "submitted_at",
                    "due_at")) {
                w.put(k, t.get(k));
            }
            return w;
        }).toList() : List.of());
        out.put("generated_at", java.time.Instant.now().toString());
        out.put("partial", !missing.isEmpty());
        out.put("missing", missing);
        return ApiResponse.ok(out);
    }

    private static final Map<String, Integer> SEVERITY_RANK = Map.of("critical", 0, "high", 1, "medium", 2, "low", 3);

    /**
     * 重点目标：告警流中航迹告警的载具，按航迹合并（最高严重程度、告警条数、最近位置），严重程度高的在前。
     */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> targets(List<Map<String, Object>> feed) {
        Map<String, Map<String, Object>> byTrack = new LinkedHashMap<>();
        for (Map<String, Object> a : feed) {
            Map<String, Object> subject = (Map<String, Object>) a.get("subject");
            if (subject == null || !"track".equals(subject.get("type")) || subject.get("track_key") == null) {
                continue;
            }
            String key = (String) subject.get("track_key");
            Map<String, Object> t = byTrack.computeIfAbsent(key, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("track_key", k);
                m.put("track_kind", subject.get("track_kind"));
                m.put("callsign", subject.get("callsign"));
                m.put("severity", a.get("severity"));
                m.put("alert_ids", new ArrayList<String>());
                m.put("rules", new ArrayList<String>());
                m.put("last_hit_at", a.get("last_hit_at"));
                m.put("position", a.get("position"));
                return m;
            });
            ((List<String>) t.get("alert_ids")).add((String) a.get("id"));
            Object rule = a.get("rule_name");
            if (rule != null && !((List<String>) t.get("rules")).contains(rule)) {
                ((List<String>) t.get("rules")).add((String) rule);
            }
            if (SEVERITY_RANK.getOrDefault((String) a.get("severity"), 9) < SEVERITY_RANK.getOrDefault((String) t.get("severity"), 9)) {
                t.put("severity", a.get("severity"));
            }
            String last = (String) a.get("last_hit_at");
            if (last != null && (t.get("last_hit_at") == null || last.compareTo((String) t.get("last_hit_at")) > 0)) {
                t.put("last_hit_at", last);
                if (a.get("position") != null) {
                    t.put("position", a.get("position"));
                }
            }
            if (t.get("callsign") == null && subject.get("callsign") != null) {
                t.put("callsign", subject.get("callsign"));
            }
        }
        return byTrack.values().stream().sorted(java.util.Comparator
                .comparing((Map<String, Object> t) -> SEVERITY_RANK.getOrDefault((String) t.get("severity"), 9))
                .thenComparing(t -> (String) t.get("last_hit_at"), java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())))
                .toList();
    }

    /**
     * 态势简报：把当前告警流、重点目标、待办整理成一段材料，以用户本人的令牌调用模型引擎的摘要能力（受本组织配额和外部模型策略约束）。
     * 没有未结束的告警时不调用模型；模型不可用时返回 {@code fallback: true} 和计数，由工作台显示按规则生成的简报。
     */
    @RequirePermission("biz.workbench:read")
    @PostMapping("/overview/brief")
    public ApiResponse<Map<String, Object>> brief(@RequestBody(required = false) Map<String, Object> body) {
        List<Map<String, Object>> feed = alerts.feed(60);
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String s : List.of("critical", "high", "medium", "low")) {
            counts.put(s, feed.stream().filter(a -> s.equals(a.get("severity"))).count());
        }
        List<Map<String, Object>> targets = targets(feed);
        out.put("counts", counts);
        out.put("targets", targets.size());
        out.put("generated_at", java.time.Instant.now().toString());
        out.put("based_on_alerts", feed.size());
        if (feed.isEmpty()) {
            out.put("fallback", true);
            return ApiResponse.ok(out);
        }
        StringBuilder text = new StringBuilder();
        text.append("Situation picture at ").append(out.get("generated_at")).append(". Open alerts: ").append(feed.size())
                .append(" (critical ").append(counts.get("critical")).append(", high ").append(counts.get("high"))
                .append(", medium ").append(counts.get("medium")).append(", low ").append(counts.get("low")).append(").\n");
        if (!targets.isEmpty()) {
            text.append("Tracked platforms with alerts: ").append(targets.size()).append(".\n");
        }
        text.append("Alerts, most severe first:\n");
        for (Map<String, Object> a : feed.subList(0, Math.min(40, feed.size()))) {
            text.append("- [").append(a.get("severity")).append("] ").append(a.get("title"));
            if (a.get("rule_name") != null) {
                text.append(" | rule: ").append(a.get("rule_name"));
            }
            text.append(" | status: ").append(a.get("status")).append(" | hits: ").append(a.get("hit_count"))
                    .append(" | last: ").append(a.get("last_hit_at"));
            if (a.get("position") instanceof Map<?, ?> pos) {
                text.append(" | at ").append(pos.get("lat")).append(",").append(pos.get("lng"));
                if (pos.get("speed_kt") != null) {
                    text.append(" ").append(pos.get("speed_kt")).append(" kt");
                }
                if (pos.get("altitude_ft") != null) {
                    text.append(" ").append(pos.get("altitude_ft")).append(" ft");
                }
            }
            text.append("\n");
        }
        Object lang = body == null ? null : body.get("target");
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("text", text.toString());
        req.put("target", lang instanceof String l && !l.isBlank() ? l : "zh");
        req.put("max_sentences", 5);
        try {
            ResponseEntity<byte[]> r = forwarder.forward(props.getModelUri(), "POST", "/v1/summarize",
                    JSON.writeValueAsBytes(req), BRIEF_TIMEOUT);
            Map<String, Object> resp = JSON.readValue(r.getBody(), Map.class);
            if (r.getStatusCode().is2xxSuccessful() && resp.get("data") instanceof Map<?, ?> d && d.get("summary") instanceof String sum
                    && !sum.isBlank()) {
                out.put("summary", sum);
                out.put("model", d.get("model_name"));
                out.put("fallback", false);
                return ApiResponse.ok(out);
            }
            out.put("error_code", resp.get("code"));
        } catch (Exception e) {
            out.put("error_code", "BIZ-DEPEND");
        }
        out.put("fallback", true);
        return ApiResponse.ok(out);
    }

    private static final Duration BRIEF_TIMEOUT = Duration.ofSeconds(80);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    @RequirePermission("biz.workbench:read")
    @GetMapping("/tasks")
    public ApiResponse<List<Map<String, Object>>> tasks(@RequestParam(required = false) String status,
                                                        @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(fusion.tasks(status, limit));
    }

    // ---------------------------------------------------------------- 转发（用户本人的令牌）

    @RequirePermission("biz.workbench:read")
    @GetMapping({"/graph/entities/**", "/graph/relations/**", "/graph/resolve", "/graph/timeline", "/lineage/**", "/assets", "/assets/**",
            "/geo-layers/**", "/tracks/**", "/gazetteer/**"})
    public ResponseEntity<byte[]> forwardGet(HttpServletRequest req) {
        return forwarder.forward(props.getDataUri(), "GET", path(req), null, FORWARD_TIMEOUT);
    }

    @RequirePermission("biz.workbench:read")
    @PostMapping({"/graph/subgraph", "/graph/paths", "/search", "/assets/correlations"})
    public ResponseEntity<byte[]> forwardQuery(HttpServletRequest req, @RequestBody byte[] body) {
        return forwarder.forward(props.getDataUri(), "POST", path(req), body, FORWARD_TIMEOUT);
    }

    /**
     * 分析员手工新增、修改候选关系，采纳公共关系（adopted_from），关联公共实体（public_entity_id）。数据/知识服务的写入权限
     * 只授予服务身份，因此本服务检查 {@code biz.graph:edit} 后以服务身份（用户所在组织）写入，原因中记录操作人。
     */
    @RequirePermission("biz.graph:edit")
    @PostMapping("/graph/changes")
    @com.basira.sdk.audit.Audited(action = "biz.graph:edit", objectType = "graph", objectId = "'changes'")
    public ApiResponse<Map<String, Object>> changes(@RequestBody Map<String, Object> body,
                                                    @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key",
                                                            required = false) String key) {
        requireNotUnderApproval(body);
        Map<String, Object> in = new LinkedHashMap<>(body);
        in.remove("curated");
        in.remove("approval_id");
        // 分析员提交的证据一律为手工证据（重新处理时不作废）；来源类别按素材来源类型确定，不采信调用方
        if (body.get("evidence") instanceof List<?> evs) {
            List<Map<String, Object>> out = new java.util.ArrayList<>();
            Map<String, String> families = new java.util.HashMap<>();
            for (Object o : evs) {
                if (!(o instanceof Map<?, ?> ev) || !(ev.get("asset_id") instanceof String assetId)) {
                    throw new com.basira.sdk.core.error.BasiraException(com.basira.biz.domain.BizErrors.BAD_REQUEST,
                            com.basira.sdk.core.error.Msg.of("biz.field", "evidence.asset_id"));
                }
                Map<String, Object> e = new LinkedHashMap<>();
                ev.forEach((k, v) -> e.put(String.valueOf(k), v));
                e.put("kind", "manual");
                e.put("source_family", families.computeIfAbsent(assetId,
                        a -> props.sourceFamily((String) data.asset(a).get("source_type"))));
                out.add(e);
            }
            in.put("evidence", out);
        }
        // 分析员提交的属性值一律为人工录入，录入人为本人；不接受调用方给出的提及（评审 R5-P04）
        if (body.get("property_values") instanceof List<?> pvs) {
            List<Map<String, Object>> out = new java.util.ArrayList<>();
            for (Object o : pvs) {
                if (!(o instanceof Map<?, ?> pv)) {
                    throw new com.basira.sdk.core.error.BasiraException(com.basira.biz.domain.BizErrors.BAD_REQUEST,
                            com.basira.sdk.core.error.Msg.of("biz.field", "property_values"));
                }
                Map<String, Object> p = new LinkedHashMap<>();
                pv.forEach((k, v) -> p.put(String.valueOf(k), v));
                p.put("kind", "manual");
                p.remove("mention_id");
                out.add(p);
            }
            in.put("property_values", out);
        }
        in.put("asserted_by", ContextHolder.require().actorId());
        String reason = com.basira.biz.support.Json.text(body, "reason", 400, true);
        in.put("reason", reason + "（" + ContextHolder.require().actorId() + "）");
        return ApiResponse.ok(data.changes(in, key));
    }

    /**
     * 审批期间锁定实体和关系：正在确认、合并、拆分、降级审批中的对象不能直接修改属性、关系，也不能录入或撤回其属性值，
     * 以免审批人看到的和最终生效的不一致。补充证据不受限制（审批通过时按 Z26 只认证据、观测时间等变化）。
     */
    private void requireNotUnderApproval(Map<String, Object> body) {
        java.util.Set<String> ids = new java.util.LinkedHashSet<>();
        for (String k : List.of("entities", "relations")) {
            if (body.get(k) instanceof List<?> l) {
                for (Object o : l) {
                    if (o instanceof Map<?, ?> m && m.get("id") instanceof String id) {
                        ids.add(id);
                    }
                }
            }
        }
        if (body.get("property_values") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && m.get("entity") instanceof String id) {
                    ids.add(id);
                }
            }
        }
        if (ids.isEmpty() || approvals == null) {
            return;
        }
        Map<String, String> locked = approvals.lockedGraphObjects(ids);
        if (!locked.isEmpty()) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.biz.domain.BizErrors.LOCKED,
                    com.basira.sdk.core.error.Msg.of("biz.graph.under_approval", String.join("、", locked.keySet())));
        }
    }

    /**
     * 确认录音中的说话人就是声纹候选中的某个实体（分析员核实后）。确认后工作台用实体名称代替 S1、S2 显示；
     * 重新处理不会清除确认。数据服务同时写入图谱：该实体的证据，以及与同一录音中其他已确认说话人的“通联”候选关系；
     * 撤销时证据作废。数据服务只接受服务身份写入，这里检查 {@code biz.speaker:confirm} 后代为写入并记下操作人。
     */
    /**
     * 归档本组织的素材：不再出现在列表、检索中，不能重新处理；原文件、处理结果、图谱证据保留，可以恢复。
     * 数据服务只接受服务身份写入，这里检查 {@code biz.asset:archive} 后代为写入并记下操作人。
     */
    /**
     * 修改音频转写：逐段改文字或说话人（说话人只能选本录音已有的）。数据服务保存为修订版本；之后由工作台提交重新处理，
     * 模型引擎按修订重新翻译、抽取实体和关系。数据服务只接受服务身份写入，这里检查 {@code biz.transcript:edit} 后代为写入。
     */
    @RequirePermission("biz.transcript:edit")
    @PostMapping("/assets/{id}/transcript")
    @com.basira.sdk.audit.Audited(action = "biz.transcript:edit", objectType = "asset", objectId = "#id")
    public ApiResponse<Map<String, Object>> editTranscript(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                           @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key",
                                                                   required = false) String key) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("edits", body.get("edits"));
        in.put("expected_version", body.get("expected_version"));
        in.put("reason", com.basira.biz.support.Json.text(body, "reason", 500, true));
        in.put("actor_id", ContextHolder.require().actorId());
        return ApiResponse.ok(data.editTranscript(id, in, key));
    }

    /** 素材的获取记录（谁、何时、以什么密级上传过同一内容）与密级、语种纠正记录（评审 Z04）。 */
    @RequirePermission("biz.workbench:read")
    @org.springframework.web.bind.annotation.GetMapping("/assets/{id}/acquisitions")
    public ApiResponse<Map<String, Object>> assetProvenance(@PathVariable String id) {
        return ApiResponse.ok(corrections.provenance(id));
    }

    /** 纠正素材的密级、语种：升密、改语种立即生效，降密走审批（评审 Z04、Z17）。 */
    @RequirePermission(com.basira.biz.assessment.AssetCorrectionService.CORRECT)
    @PostMapping("/assets/{id}:correct")
    @com.basira.sdk.audit.Audited(action = "biz.asset:correct", objectType = "asset", objectId = "#id", sensitive = true)
    public ApiResponse<Map<String, Object>> correctAsset(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                         @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key",
                                                                 required = false) String key) {
        return ApiResponse.ok(corrections.correct(id, body, key));
    }

    @RequirePermission("biz.asset:archive")
    @PostMapping("/assets/{id}:archive")
    @com.basira.sdk.audit.Audited(action = "biz.asset:archive", objectType = "asset", objectId = "#id")
    public ApiResponse<Map<String, Object>> archiveAsset(@PathVariable String id, @RequestBody Map<String, Object> body,
                                                         @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key",
                                                                 required = false) String key) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("reason", com.basira.biz.support.Json.text(body, "reason", 500, true));
        in.put("actor_id", ContextHolder.require().actorId());
        return ApiResponse.ok(data.archiveAsset(id, in, key));
    }

    @RequirePermission("biz.asset:archive")
    @PostMapping("/assets/{id}:restore")
    @com.basira.sdk.audit.Audited(action = "biz.asset:restore", objectType = "asset", objectId = "#id")
    public ApiResponse<Map<String, Object>> restoreAsset(@PathVariable String id,
                                                         @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key",
                                                                 required = false) String key) {
        return ApiResponse.ok(data.restoreAsset(id, Map.of("actor_id", ContextHolder.require().actorId()), key));
    }

    @RequirePermission("biz.speaker:confirm")
    @PostMapping("/assets/{id}/speakers/{label}:confirm")
    @com.basira.sdk.audit.Audited(action = "biz.speaker:confirm", objectType = "asset", objectId = "#id")
    public ApiResponse<Map<String, Object>> confirmSpeaker(@PathVariable String id, @PathVariable String label,
                                                           @RequestBody Map<String, Object> body,
                                                           @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key",
                                                                   required = false) String key) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("entity_id", com.basira.biz.support.Json.text(body, "entity_id", 40, true));
        in.put("reason", com.basira.biz.support.Json.text(body, "reason", 500, true));
        in.put("actor_id", ContextHolder.require().actorId());
        // 确认时写入图谱的证据按素材来源类型归入来源类别（与融合相同）
        in.put("source_family", props.sourceFamily((String) data.asset(id).get("source_type")));
        return ApiResponse.ok(data.confirmSpeaker(id, speakerLabel(label), in, key));
    }

    @RequirePermission("biz.speaker:confirm")
    @PostMapping("/assets/{id}/speakers/{label}:unconfirm")
    @com.basira.sdk.audit.Audited(action = "biz.speaker:unconfirm", objectType = "asset", objectId = "#id")
    public ApiResponse<Map<String, Object>> revokeSpeaker(@PathVariable String id, @PathVariable String label,
                                                          @RequestBody Map<String, Object> body,
                                                          @org.springframework.web.bind.annotation.RequestHeader(value = "Idempotency-Key",
                                                                  required = false) String key) {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("reason", com.basira.biz.support.Json.text(body, "reason", 500, true));
        in.put("actor_id", ContextHolder.require().actorId());
        return ApiResponse.ok(data.revokeSpeaker(id, speakerLabel(label), in, key));
    }

    private static final java.util.regex.Pattern SPEAKER_LABEL = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private static String speakerLabel(String label) {
        if (label == null || !SPEAKER_LABEL.matcher(label).matches()) {
            throw new com.basira.sdk.core.error.BasiraException(com.basira.biz.domain.BizErrors.BAD_REQUEST,
                    com.basira.sdk.core.error.Msg.of("biz.field", "label"));
        }
        return label;
    }

    private static String path(HttpServletRequest req) {
        String p = req.getRequestURI();
        String ctx = req.getContextPath();
        return ctx != null && !ctx.isEmpty() && p.startsWith(ctx) ? p.substring(ctx.length()) : p;
    }
}
