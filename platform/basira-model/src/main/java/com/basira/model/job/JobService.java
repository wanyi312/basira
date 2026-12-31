package com.basira.model.job;

import com.basira.model.config.ModelProperties;
import com.basira.model.data.DataClient;
import com.basira.model.domain.ModelErrors;
import com.basira.model.ontology.OntologyStore;
import com.basira.model.pipeline.PipelineDef;
import com.basira.model.pipeline.PipelineStore;
import com.basira.model.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.task.TaskStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 作业（《模型引擎服务详细设计》3.2）：创建、查询、继续、取消，以及步骤完成后的推进。
 * 所有方法在调用方的组织上下文中执行，作业和步骤受行级安全约束。
 */
public class JobService {

    public static final String TOPIC = "model.events";
    public static final String TASK_TOPIC = "task.events";
    public static final String TASK_TYPE = "model.pipeline";
    private static final Logger log = LoggerFactory.getLogger(JobService.class);
    private static final Set<String> ACTIVE = Set.of("WAITING", "PENDING", "RUNNING");
    private static final int MAX_REPROCESS = 500;

    public record Job(String id, String orgId, String assetId, String sourceType, String mimeType, String language,
                      Long durationMs, String classification, String pipelineCode, int pipelineVersion,
                      int ontologyVersion, int priority, String status, String reason, String waitingReason,
                      String createdBy) {
    }

    public record Step(String jobId, String stepId, String capability, List<String> dependsOn, boolean optional,
                       String condition, Map<String, Object> params, String status, int attempts, String providerId,
                       String errorCode, Map<String, Object> output) {
    }

    private final JdbcTemplate jdbc;
    private final PipelineStore pipelines;
    private final OntologyStore ontology;
    private final DataClient data;
    private final EventPublisher events;
    private final ModelProperties props;
    private final Clock clock;

    public JobService(JdbcTemplate jdbc, PipelineStore pipelines, OntologyStore ontology, DataClient data,
                      EventPublisher events, ModelProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.pipelines = pipelines;
        this.ontology = ontology;
        this.data = data;
        this.events = events;
        this.props = props;
        this.clock = clock;
    }

    // ---------- 创建 ----------

    /** 消费 {@code data.asset.stored}：按素材类型选择流水线。重复事件、已有入库作业时不重复创建。 */
    @Transactional
    public Optional<String> ingest(Map<String, Object> asset) {
        BasiraContext ctx = ContextHolder.require();
        String assetId = str(asset, "asset_id");
        if (assetId == null) {
            throw new IllegalArgumentException("asset_id missing");
        }
        String sourceType = str(asset, "source_type");
        Optional<PipelineStore.Pipeline> p = sourceType == null ? Optional.empty() : pipelines.select(ctx.orgId(), sourceType);
        if (p.isEmpty()) {
            log.info("No pipeline for asset {} of type {}", assetId, sourceType);
            return Optional.empty();
        }
        Integer exists = jdbc.queryForObject("SELECT count(*) FROM me_job WHERE asset_id = ? AND reason = 'INGEST'",
                Integer.class, assetId);
        if (exists != null && exists > 0) {
            return Optional.empty();
        }
        // 密级、语种等以数据服务的当前值为准，不用事件里的（事件不保证顺序：改密级的事件可能先于入库事件到达，
        // 这时按事件里的旧密级建作业，内容可能被送到密级上限更低的外部模型。见 SDK 设计 2.6“事件顺序”）
        Map<String, Object> current;
        try {
            current = assetMeta(ctx.orgId(), assetId);
        } catch (BasiraException e) {
            log.info("Asset {} stored but cannot be processed now: {}", assetId, e.errorCode().code());
            return Optional.empty();
        }
        Map<String, Object> merged = new HashMap<>(asset);
        merged.putAll(current);
        int priority = Orgs.PUBLIC.equals(ctx.orgId()) ? 2 : 1;
        return Optional.of(create(ctx, assetId, merged, p.get(), "INGEST", priority, ctx.actorId()));
    }

    /**
     * 消费 {@code data.transcript.revised}：分析员修改了音频转写，按修订重新翻译、抽取（{@code audio.edited}，优先级 P1，
     * 记在修改人名下）。素材已不能处理（归档等）时不创建。
     */
    @Transactional
    public Optional<String> transcriptRevised(Map<String, Object> event) {
        BasiraContext ctx = ContextHolder.require();
        String assetId = str(event, "asset_id");
        if (assetId == null) {
            throw new IllegalArgumentException("asset_id missing");
        }
        Map<String, Object> asset;
        try {
            asset = assetMeta(ctx.orgId(), assetId);
        } catch (BasiraException e) {
            log.info("Transcript revised but asset {} cannot be processed: {}", assetId, e.errorCode().code());
            return Optional.empty();
        }
        Optional<PipelineStore.Pipeline> p = pipelines.byCode(ctx.orgId(), EDITED_AUDIO, null);
        if (p.isEmpty()) {
            log.warn("No {} pipeline for asset {}", EDITED_AUDIO, assetId);
            return Optional.empty();
        }
        String actor = str(event, "actor_id");
        return Optional.of(create(ctx, assetId, asset, p.get(), "REPROCESS", 1, actor != null ? actor : ctx.actorId()));
    }

    /**
     * 素材密级变更（{@code data.asset.reclassified}，评审 Z04、Z17）：未完成作业改用新的密级路由；升密时检查已完成的步骤中
     * 有没有交给了最高密级低于新密级的提供方（例如按“内部”发往云上模型，后来纠正为“秘密”），有就发出
     * {@code me.asset.exposure}，由通知服务告知平台安全管理员，按安全事件处置。
     */
    public Map<String, Object> assetReclassified(Map<String, Object> event) {
        BasiraContext ctx = ContextHolder.require();
        String assetId = str(event, "asset_id");
        String to = str(event, "to");
        List<String> levels = props.getClassificationLevels();
        if (assetId == null || to == null || !levels.contains(to)) {
            throw new IllegalArgumentException("asset_id or to missing");
        }
        int updated = jdbc.update("UPDATE me_job SET classification = ? WHERE asset_id = ? AND status IN ('QUEUED', 'RUNNING')", to, assetId);
        List<Map<String, Object>> exposed = new ArrayList<>();
        jdbc.query("""
                SELECT j.id AS job_id, s.step_id, p.id AS provider_id, p.name, p.network, p.max_classification, s.finished_at
                FROM me_job j JOIN me_job_step s ON s.job_id = j.id JOIN me_provider p ON p.id = s.provider_id
                WHERE j.asset_id = ? AND s.status = 'SUCCEEDED' ORDER BY s.finished_at""", rs -> {
            String max = rs.getString("max_classification");
            if (levels.indexOf(max) < levels.indexOf(to)) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("job_id", rs.getString("job_id"));
                m.put("step_id", rs.getString("step_id"));
                m.put("provider_id", rs.getString("provider_id"));
                m.put("provider_name", rs.getString("name"));
                m.put("network", rs.getString("network"));
                m.put("max_classification", max);
                exposed.add(m);
            }
        }, assetId);
        if (!exposed.isEmpty()) {
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("asset_id", assetId);
            d.put("from", str(event, "from"));
            d.put("to", to);
            d.put("reason", str(event, "reason"));
            d.put("actor_id", str(event, "actor_id"));
            d.put("steps", exposed);
            d.put("external", exposed.stream().anyMatch(m -> "EXTERNAL".equals(m.get("network"))));
            events.publish(TOPIC, assetId, "me.asset.exposure", d);
            log.warn("Asset {} reclassified to {}: {} step(s) were processed by providers cleared below it", assetId, to, exposed.size());
        }
        return Map.of("jobs_updated", updated, "exposed_steps", exposed.size());
    }

    /** 素材语种纠正（{@code data.asset.corrected}）：未完成作业改用新的语种。已完成的作业不动，需要时由分析员重新处理。 */
    @SuppressWarnings("unchecked")
    public int assetCorrected(Map<String, Object> event) {
        String assetId = str(event, "asset_id");
        if (assetId == null || !(event.get("language") instanceof Map<?, ?> lang) || !(lang.get("to") instanceof String to)) {
            return 0;
        }
        return jdbc.update("UPDATE me_job SET language = ? WHERE asset_id = ? AND status IN ('QUEUED', 'RUNNING')", to, assetId);
    }

    /** {@code POST /jobs}：手工提交（指定素材，可指定流水线编码和版本）。 */
    @Transactional
    public Map<String, Object> submit(Map<String, Object> body) {
        BasiraContext ctx = requireDataOrg();
        String assetId = str(body, "asset_id");
        if (assetId == null || assetId.length() > 40) {
            throw bad("asset_id");
        }
        Map<String, Object> asset = assetMeta(ctx.orgId(), assetId);
        PipelineStore.Pipeline p = choose(ctx.orgId(), asset, str(body, "pipeline_code"), intOf(body.get("pipeline_version")));
        String id = create(ctx, assetId, asset, p, "MANUAL", 1, ctx.actorId());
        return get(id);
    }

    /** {@code POST /jobs:reprocess}：对一批素材按指定流水线（版本）重新处理，优先级 P3。 */
    @Transactional
    public Map<String, Object> reprocess(Map<String, Object> body) {
        BasiraContext ctx = requireDataOrg();
        if (!(body.get("asset_ids") instanceof List<?> ids) || ids.isEmpty() || ids.size() > MAX_REPROCESS) {
            throw bad("asset_ids");
        }
        String code = str(body, "pipeline_code");
        Integer version = intOf(body.get("pipeline_version"));
        List<String> created = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (Object o : ids) {
            String assetId = String.valueOf(o);
            try {
                Map<String, Object> asset = assetMeta(ctx.orgId(), assetId);
                PipelineStore.Pipeline p = choose(ctx.orgId(), asset, code, version);
                created.add(create(ctx, assetId, asset, p, "REPROCESS", 3, ctx.actorId()));
            } catch (BasiraException e) {
                skipped.add(Map.of("asset_id", assetId, "code", e.errorCode().code()));
            }
        }
        return Map.of("jobs", created, "skipped", skipped);
    }

    /**
     * 平台管理员重新处理公共素材时要处理的素材：{@code since} 之后入库的、指定类型的公共素材，按入库时间倒序。
     * 在公共组织的上下文中调用（行级安全）。
     */
    public List<String> publicAssets(String sourceType, Instant since, int limit) {
        return jdbc.queryForList("SELECT asset_id FROM me_job WHERE org_id = ? AND reason = 'INGEST' AND source_type = ?"
                + " AND created_at >= ? ORDER BY created_at DESC LIMIT ?", String.class, Orgs.PUBLIC, sourceType, Sql.ts(since), limit);
    }

    /**
     * 平台管理员重新处理一项公共素材（优先级 P3，记在管理员名下）。在公共组织的上下文和事务中调用。
     * 已有排队或处理中的作业时跳过（重复点击不重复创建）。
     */
    public String reprocessPublic(String assetId, String actorId) {
        BasiraContext ctx = ContextHolder.require();
        if (!Orgs.PUBLIC.equals(ctx.orgId())) {
            throw new BasiraException(ModelErrors.ORG_NOT_ALLOWED);
        }
        Integer busy = jdbc.queryForObject("SELECT count(*) FROM me_job WHERE asset_id = ? AND status IN ('QUEUED', 'RUNNING')",
                Integer.class, assetId);
        if (busy != null && busy > 0) {
            throw new BasiraException(ModelErrors.STATE, Msg.of("me.job.asset_state", "PROCESSING"));
        }
        Map<String, Object> asset = assetMeta(ctx.orgId(), assetId);
        PipelineStore.Pipeline p = choose(ctx.orgId(), asset, null, null);
        return create(ctx, assetId, asset, p, "REPROCESS", 3, actorId);
    }

    /** 按人工修订转写处理音频的流水线。 */
    static final String EDITED_AUDIO = "audio.edited";

    private PipelineStore.Pipeline choose(String orgId, Map<String, Object> asset, String code, Integer version) {
        // 转写有人工修订的音频：不指定流水线时按修订处理（不重新转写，免得覆盖人工修改）；要重新转写须明确指定流水线
        if (code == null && "audio".equals(str(asset, "source_type")) && intOf(asset.get("transcript_version")) != null
                && intOf(asset.get("transcript_version")) > 0) {
            Optional<PipelineStore.Pipeline> edited = pipelines.byCode(orgId, EDITED_AUDIO, null);
            if (edited.isPresent()) {
                return edited.get();
            }
        }
        Optional<PipelineStore.Pipeline> p = code == null ? pipelines.select(orgId, str(asset, "source_type"))
                : pipelines.byCode(orgId, code, version);
        return p.orElseThrow(() -> new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.job.no_pipeline")));
    }

    private Map<String, Object> assetMeta(String orgId, String assetId) {
        Map<String, Object> a;
        try {
            a = data.asset(orgId, assetId);
        } catch (DataClient.NotFound e) {
            throw new BasiraException(ModelErrors.ASSET_NOT_FOUND);
        }
        // 只处理本组织的素材（公共素材由公共信源的入库事件触发）；数据服务返回的组织必须一致
        if (!orgId.equals(a.get("org_id"))) {
            throw new BasiraException(ModelErrors.ASSET_NOT_FOUND);
        }
        if (!Set.of("STORED", "PROCESSING", "PROCESSED", "FAILED").contains(String.valueOf(a.get("status")))) {
            throw new BasiraException(ModelErrors.STATE, Msg.of("me.job.asset_state", a.get("status")));
        }
        Map<String, Object> m = new HashMap<>(a);
        m.put("asset_id", assetId);
        return m;
    }

    private String create(BasiraContext ctx, String assetId, Map<String, Object> asset, PipelineStore.Pipeline p,
                          String reason, int priority, String createdBy) {
        int ontologyVersion = ontology.current().version();
        String classification = classification(ctx.orgId(), str(asset, "classification"));
        String id = Ids.next("JOB");
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO me_job (id, org_id, asset_id, source_type, mime_type, language, duration_ms, classification,
                  pipeline_code, pipeline_version, ontology_version, priority, status, reason, created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'QUEUED', ?, ?, ?)""",
                id, ctx.orgId(), assetId, str(asset, "source_type"), str(asset, "mime_type"), str(asset, "language"),
                asset.get("duration_ms") instanceof Number n ? n.longValue() : null, classification, p.code(), p.version(),
                ontologyVersion, priority, reason, cut(createdBy, 48), Sql.ts(now));
        for (PipelineDef.Step s : p.def().withStore()) {
            jdbc.update("""
                    INSERT INTO me_job_step (job_id, step_id, org_id, capability, depends_on, optional, condition, params,
                      status, priority, next_attempt_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'WAITING', ?, ?)""", id, s.id(), ctx.orgId(), s.capability(),
                    Sql.array(s.dependsOn()), s.optional(), s.when(), Sql.jsonb(s.params()), priority, Sql.ts(now));
        }
        advance(id);
        taskEvent(load(id), 0);
        return id;
    }

    /** 未标注密级的公开数据按最低档，组织数据按“内部”（4.2）；未知的密级按最高档。 */
    String classification(String orgId, String declared) {
        if (declared == null || declared.isBlank()) {
            List<String> levels = props.getClassificationLevels();
            return Orgs.PUBLIC.equals(orgId) ? levels.get(0) : levels.get(Math.min(1, levels.size() - 1));
        }
        return props.getClassificationLevels().contains(declared) ? declared
                : props.getClassificationLevels().get(props.getClassificationLevels().size() - 1);
    }

    // ---------- 查询 ----------

    public Map<String, Object> get(String id) {
        Job j = find(id).orElseThrow(() -> new BasiraException(ModelErrors.JOB_NOT_FOUND));
        Map<String, Object> m = view(j);
        List<Map<String, Object>> steps = new ArrayList<>();
        jdbc.query("SELECT * FROM me_job_step WHERE job_id = ? ORDER BY started_at NULLS LAST, step_id", rs -> {
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("step_id", rs.getString("step_id"));
            s.put("capability", rs.getString("capability"));
            s.put("status", rs.getString("status"));
            s.put("optional", rs.getBoolean("optional"));
            s.put("attempts", rs.getInt("attempts"));
            s.put("provider_id", rs.getString("provider_id"));
            s.put("model_name", rs.getString("model_name"));
            s.put("model_version", rs.getString("model_version"));
            s.put("prompt_version", Sql.integer(rs, "prompt_version"));
            s.put("network", rs.getString("network"));
            s.put("metrics", Sql.map(rs, "metrics"));
            s.put("error_code", rs.getString("error_code"));
            s.put("started_at", Sql.iso(rs, "started_at"));
            s.put("finished_at", Sql.iso(rs, "finished_at"));
            steps.add(s);
        }, id);
        m.put("steps", steps);
        return m;
    }

    public List<Map<String, Object>> byAsset(String assetId) {
        return jdbc.query("SELECT * FROM me_job WHERE asset_id = ? ORDER BY created_at DESC LIMIT 50",
                (rs, i) -> view(row(rs)), assetId);
    }

    Optional<Job> find(String id) {
        return jdbc.query("SELECT * FROM me_job WHERE id = ?", (rs, i) -> row(rs), id).stream().findFirst();
    }

    Job load(String id) {
        return find(id).orElseThrow(() -> new BasiraException(ModelErrors.JOB_NOT_FOUND));
    }

    // ---------- 继续、取消 ----------

    /** 从失败的步骤继续：失败步骤重新排队（尝试次数清零），因依赖失败而跳过的步骤重新等待。 */
    @Transactional
    public Map<String, Object> resume(String id) {
        return resume(id, null);
    }

    /**
     * 从失败步骤继续。{@code language} 只用于因语种失败的作业（转写服务不猜语种：没有语种或语种不受支持），
     * 改为人指定的语种后重新转写；写入时素材语种随之更新。
     */
    @Transactional
    public Map<String, Object> resume(String id, String language) {
        requireDataOrg();
        Job j = lockJob(id);
        TaskStatus from = TaskStatus.valueOf(j.status());
        if (from != TaskStatus.FAILED && from != TaskStatus.PARTIAL) {
            throw new BasiraException(ModelErrors.STATE, Msg.of("me.job.state", j.status()));
        }
        if (language != null) {
            String lang = language.strip().toLowerCase(java.util.Locale.ROOT);
            if (!lang.matches("[a-z]{2,3}")) {
                throw bad("language");
            }
            Integer languageFailures = jdbc.queryForObject("""
                    SELECT count(*) FROM me_job_step WHERE job_id = ? AND status = 'FAILED' AND error_code IN (?, ?)""",
                    Integer.class, id, com.basira.model.provider.OpenAiCompatibleClient.LANGUAGE_REQUIRED,
                    com.basira.model.provider.OpenAiCompatibleClient.LANGUAGE_UNSUPPORTED);
            if (languageFailures == null || languageFailures == 0) {
                throw new BasiraException(ModelErrors.STATE, Msg.of("me.job.language_not_failed"));
            }
            jdbc.update("UPDATE me_job SET language = ? WHERE id = ?", lang, id);
        }
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE me_job_step SET status = 'PENDING', attempts = 0, failed_providers = '{}', next_attempt_at = ?,
                  error_code = NULL, error_msg = NULL, finished_at = NULL
                WHERE job_id = ? AND status = 'FAILED'""", Sql.ts(now), id);
        jdbc.update("""
                UPDATE me_job_step SET status = 'WAITING', error_code = NULL, finished_at = NULL
                WHERE job_id = ? AND (step_id = ? OR (status = 'SKIPPED' AND error_code = 'DEPENDENCY_FAILED'))""",
                id, PipelineDef.STORE_STEP);
        jdbc.update("""
                UPDATE me_job SET status = 'QUEUED', error_code = NULL, error_msg = NULL, finished_at = NULL,
                  version = version + 1 WHERE id = ?""", id);
        advance(id);
        taskEvent(load(id), null);
        return get(id);
    }

    @Transactional
    public Map<String, Object> cancel(String id) {
        requireDataOrg();
        Job j = lockJob(id);
        if (!TaskStatus.valueOf(j.status()).canMoveTo(TaskStatus.CANCELLED)) {
            throw new BasiraException(ModelErrors.STATE, Msg.of("me.job.state", j.status()));
        }
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE me_job_step SET status = 'CANCELLED', lease_until = NULL, run_token = NULL, finished_at = ?
                WHERE job_id = ? AND status IN ('WAITING', 'PENDING', 'RUNNING')""", Sql.ts(now), id);
        jdbc.update("UPDATE me_job SET status = 'CANCELLED', finished_at = ?, waiting_reason = NULL, version = version + 1 WHERE id = ?",
                Sql.ts(now), id);
        taskEvent(load(id), null);
        return get(id);
    }

    Job lockJob(String id) {
        return jdbc.query("SELECT * FROM me_job WHERE id = ? FOR UPDATE", (rs, i) -> row(rs), id).stream().findFirst()
                .orElseThrow(() -> new BasiraException(ModelErrors.JOB_NOT_FOUND));
    }

    // ---------- 推进 ----------

    /**
     * 根据步骤状态推进作业（在调用方事务中，作业行已加锁或刚创建）：
     * 依赖都结束的等待步骤，条件成立则可执行、不成立则跳过、依赖失败则跳过（DEPENDENCY_FAILED）；
     * 写入步骤只在没有必需步骤失败时执行。最后按步骤状态确定作业状态并发出事件。
     */
    void advance(String jobId) {
        Job job = load(jobId);
        if (!ACTIVE_JOB.contains(job.status())) {
            return;
        }
        Instant now = clock.instant();
        Map<String, Step> steps = steps(jobId);
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Step s : steps.values()) {
                if (!"WAITING".equals(s.status())) {
                    continue;
                }
                List<Step> deps = s.dependsOn().stream().map(steps::get).toList();
                if (deps.stream().anyMatch(d -> ACTIVE.contains(d.status()))) {
                    continue;
                }
                String next;
                String code = null;
                if (PipelineDef.STORE_STEP.equals(s.stepId())) {
                    // 采集事实层（转写、文字识别、文本提取）成功就写入；加工层（翻译、抽取）失败时作业记为部分完成（评审 Z09）
                    if (requiredFailure(steps.values()) && !factsAvailable(steps.values())) {
                        continue;
                    }
                    next = "PENDING";
                } else if (deps.stream().anyMatch(JobService::failedOrBlocked)) {
                    next = "SKIPPED";
                    code = "DEPENDENCY_FAILED";
                } else if (!com.basira.model.pipeline.PipelineDef.evaluate(s.condition(), facts(job, steps))) {
                    next = "SKIPPED";
                } else {
                    next = "PENDING";
                }
                jdbc.update("""
                        UPDATE me_job_step SET status = ?, error_code = ?, next_attempt_at = ?,
                          finished_at = CASE WHEN ? = 'SKIPPED' THEN ?::timestamptz END
                        WHERE job_id = ? AND step_id = ?""", next, code, Sql.ts(now), next, Sql.ts(now), jobId, s.stepId());
                steps.put(s.stepId(), new Step(s.jobId(), s.stepId(), s.capability(), s.dependsOn(), s.optional(),
                        s.condition(), s.params(), next, s.attempts(), s.providerId(), code, s.output()));
                changed = true;
            }
        }
        conclude(job, steps, now);
    }

    private static final Set<String> ACTIVE_JOB = Set.of("QUEUED", "RUNNING");

    /** 采集事实层：产出原文分段的能力。 */
    static final Set<String> FACT_CAPABILITIES = Set.of("asr", "ocr", "text.extract", "text.load", "transcript.load");

    /** 至少一个采集事实层步骤成功（有原文可写入）。 */
    private static boolean factsAvailable(Collection<Step> steps) {
        return steps.stream().anyMatch(s -> FACT_CAPABILITIES.contains(s.capability()) && "SUCCEEDED".equals(s.status())
                && s.output() != null && s.output().get("segments") instanceof List<?> l && !l.isEmpty());
    }

    /** 原因取真正失败的步骤（如文字提取 NO_TEXT），而不是因它而跳过的下游步骤（DEPENDENCY_FAILED）。 */
    private static Step firstFailure(Collection<Step> steps) {
        return steps.stream().filter(s -> !s.optional() && "FAILED".equals(s.status()) && s.errorCode() != null)
                .findFirst()
                // 必需步骤因可选步骤失败（如文字识别失败）而无法执行：报可选步骤的原因
                .or(() -> steps.stream().filter(s -> "FAILED".equals(s.status()) && s.errorCode() != null).findFirst())
                .or(() -> steps.stream().filter(s -> !s.optional() && failedOrBlocked(s)).findFirst())
                .orElseThrow();
    }

    private void conclude(Job job, Map<String, Step> steps, Instant now) {
        Step store = steps.get(PipelineDef.STORE_STEP);
        boolean running = steps.values().stream().anyMatch(s -> !s.stepId().equals(PipelineDef.STORE_STEP)
                && ("PENDING".equals(s.status()) || "RUNNING".equals(s.status())));
        TaskStatus target = null;
        String errorCode = null;
        String errorStep = null;
        if ("SUCCEEDED".equals(store.status())) {
            boolean partial = steps.values().stream().anyMatch(JobService::failedOrBlocked);
            target = partial ? TaskStatus.PARTIAL : TaskStatus.SUCCEEDED;
            if (requiredFailure(steps.values())) {
                // 已写入转写或文本，但必需的加工步骤失败：保留原因，界面据此提示缺了什么、可以从失败步骤继续
                Step f = firstFailure(steps.values());
                errorCode = f.errorCode();
                errorStep = f.stepId();
            }
        } else if ("FAILED".equals(store.status())) {
            target = TaskStatus.FAILED;
            errorCode = store.errorCode();
            errorStep = store.stepId();
        } else if (requiredFailure(steps.values()) && !running && "WAITING".equals(store.status())) {
            // 写入步骤仍在等待，说明没有可写入的原文（采集事实层也失败了）
            target = TaskStatus.FAILED;
            Step f = firstFailure(steps.values());
            errorCode = f.errorCode();
            errorStep = f.stepId();
        }
        if (target == null) {
            return;
        }
        if (TaskStatus.valueOf(job.status()) == TaskStatus.QUEUED) {
            // 从未运行过（例如全部步骤被跳过）也要经过 RUNNING，保持统一任务模型的状态流转
            jdbc.update("UPDATE me_job SET status = 'RUNNING', started_at = coalesce(started_at, ?) WHERE id = ?",
                    Sql.ts(now), job.id());
        }
        jdbc.update("""
                UPDATE me_job SET status = ?, error_code = ?, error_msg = ?, waiting_reason = NULL, finished_at = ?,
                  version = version + 1 WHERE id = ?""", target.name(), errorCode, errorStep, Sql.ts(now), job.id());
        Job done = load(job.id());
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("job_id", done.id());
        d.put("task_id", done.id());
        d.put("asset_id", done.assetId());
        d.put("status", done.status());
        d.put("pipeline_code", done.pipelineCode());
        d.put("pipeline_version", done.pipelineVersion());
        d.put("ontology_version", done.ontologyVersion());
        d.put("reason", done.reason());
        if (target == TaskStatus.FAILED) {
            d.put("error_code", errorCode);
            d.put("failed_step", errorStep);
            events.publish(TOPIC, done.id(), "me.job.failed", d);
        } else {
            if (store.output() != null) {
                d.put("counts", store.output().get("counts"));
            }
            if (errorCode != null) {
                // 部分完成：已写入原文，但必需的加工步骤失败
                d.put("error_code", errorCode);
                d.put("failed_step", errorStep);
            }
            events.publish(TOPIC, done.id(), "me.job.completed", d);
        }
        taskEvent(done, target == TaskStatus.FAILED ? null : 100, errorCode);
    }

    private static boolean failedOrBlocked(Step s) {
        return "FAILED".equals(s.status()) || ("SKIPPED".equals(s.status()) && "DEPENDENCY_FAILED".equals(s.errorCode()));
    }

    private static boolean requiredFailure(java.util.Collection<Step> steps) {
        return steps.stream().anyMatch(s -> !s.optional() && !PipelineDef.STORE_STEP.equals(s.stepId()) && failedOrBlocked(s));
    }

    /** 条件求值用的字段（白名单）。语种取已完成步骤识别的结果。 */
    private static Map<String, String> facts(Job job, Map<String, Step> steps) {
        Map<String, String> f = new HashMap<>();
        String lang = null;
        for (Step s : steps.values()) {
            if (("lang.detect".equals(s.capability()) || "asr".equals(s.capability())) && "SUCCEEDED".equals(s.status())
                    && s.output() != null && s.output().get("language") instanceof String l) {
                lang = l;
            }
        }
        f.put("language", lang != null ? lang : com.basira.model.capability.Texts.normalizeLang(job.language()));
        f.put("source_type", job.sourceType());
        f.put("classification", job.classification());
        f.put("org_type", Orgs.PUBLIC.equals(job.orgId()) ? "public" : "org");
        return f;
    }

    Map<String, Step> steps(String jobId) {
        Map<String, Step> m = new LinkedHashMap<>();
        jdbc.query("SELECT * FROM me_job_step WHERE job_id = ? ORDER BY step_id", rs -> {
            m.put(rs.getString("step_id"), stepRow(rs));
        }, jobId);
        return m;
    }

    static Step stepRow(ResultSet rs) throws SQLException {
        Map<String, Object> out = Sql.map(rs, "output");
        return new Step(rs.getString("job_id"), rs.getString("step_id"), rs.getString("capability"),
                Sql.strings(rs, "depends_on"), rs.getBoolean("optional"), rs.getString("condition"), Sql.map(rs, "params"),
                rs.getString("status"), rs.getInt("attempts"), rs.getString("provider_id"), rs.getString("error_code"),
                out);
    }

    /** 统一任务事件（通知交付服务据此推送进度）。progress 为空时按已结束的步骤比例计算。 */
    void taskEvent(Job j, Integer progress) {
        taskEvent(j, progress, null);
    }

    /** 失败时带错误码（数据服务据此把素材标为处理失败并显示原因）。 */
    void taskEvent(Job j, Integer progress, String errorCode) {
        int p;
        if (progress != null) {
            p = progress;
        } else {
            Integer total = jdbc.queryForObject("SELECT count(*) FROM me_job_step WHERE job_id = ?", Integer.class, j.id());
            Integer done = jdbc.queryForObject("""
                    SELECT count(*) FROM me_job_step WHERE job_id = ? AND status IN ('SUCCEEDED', 'SKIPPED', 'FAILED', 'CANCELLED')""",
                    Integer.class, j.id());
            p = total == null || total == 0 ? 0 : Math.min(99, done * 100 / total);
        }
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("task_id", j.id());
        d.put("type", TASK_TYPE);
        d.put("status", j.status());
        d.put("progress", p);
        d.put("asset_id", j.assetId());
        d.put("created_by", j.createdBy());
        d.put("title", j.pipelineCode());
        if (j.waitingReason() != null) {
            d.put("waiting_reason", j.waitingReason());
        }
        if (errorCode != null) {
            d.put("error_code", errorCode);
        }
        events.publish(TASK_TOPIC, j.id(), "task.status-changed", d);
    }

    static Job row(ResultSet rs) throws SQLException {
        return new Job(rs.getString("id"), rs.getString("org_id"), rs.getString("asset_id"), rs.getString("source_type"),
                rs.getString("mime_type"), rs.getString("language"), Sql.lng(rs, "duration_ms"),
                rs.getString("classification"), rs.getString("pipeline_code"), rs.getInt("pipeline_version"),
                rs.getInt("ontology_version"), rs.getInt("priority"), rs.getString("status"), rs.getString("reason"),
                rs.getString("waiting_reason"), rs.getString("created_by"));
    }

    private Map<String, Object> view(Job j) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", j.id());
        m.put("org_id", j.orgId());
        m.put("asset_id", j.assetId());
        m.put("source_type", j.sourceType());
        m.put("classification", j.classification());
        m.put("pipeline_code", j.pipelineCode());
        m.put("pipeline_version", j.pipelineVersion());
        m.put("ontology_version", j.ontologyVersion());
        m.put("priority", "P" + j.priority());
        m.put("status", j.status());
        m.put("reason", j.reason());
        m.put("waiting_reason", j.waitingReason());
        Map<String, Object> times = jdbc.queryForMap(
                "SELECT error_code, error_msg, created_at, started_at, finished_at FROM me_job WHERE id = ?", j.id());
        m.put("error_code", times.get("error_code"));
        m.put("failed_step", times.get("error_msg"));
        m.put("created_at", iso(times.get("created_at")));
        m.put("started_at", iso(times.get("started_at")));
        m.put("finished_at", iso(times.get("finished_at")));
        // 声明语种与正文文字不符（评审 Z45）：素材页提示核对
        jdbc.query("SELECT output->'conflict' AS c FROM me_job_step WHERE job_id = ? AND capability = 'lang.detect' AND output->'conflict' IS NOT NULL",
                rs -> {
                    Map<String, Object> c = Sql.map(rs, "c");
                    if (c != null && !c.isEmpty()) {
                        m.put("language_conflict", c);
                    }
                }, j.id());
        return m;
    }

    private static String iso(Object ts) {
        return ts instanceof java.sql.Timestamp t ? t.toInstant().toString() : null;
    }

    private static BasiraContext requireDataOrg() {
        BasiraContext ctx = ContextHolder.require();
        if (Orgs.PLATFORM.equals(ctx.orgId())) {
            throw new BasiraException(ModelErrors.ORG_NOT_ALLOWED);
        }
        return ctx;
    }

    static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? null : v.toString();
    }

    static Integer intOf(Object o) {
        return o instanceof Number n ? Integer.valueOf(n.intValue()) : null;
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    private static BasiraException bad(String field) {
        return new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", field));
    }
}
