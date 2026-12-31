package com.basira.model.job;

import com.basira.model.capability.Capabilities;
import com.basira.model.capability.StepContext;
import com.basira.model.capability.StepResult;
import com.basira.model.config.ModelProperties;
import com.basira.model.provider.CapacityGate;
import com.basira.model.provider.CircuitBreakers;
import com.basira.model.provider.ModelCallException;
import com.basira.model.provider.Provider;
import com.basira.model.provider.ProviderLimiter;
import com.basira.model.provider.Usage;
import com.basira.model.quota.QuotaService;
import com.basira.model.routing.RouteRequest;
import com.basira.model.routing.Router;
import com.basira.model.support.OrgScope;
import com.basira.model.support.Sql;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 作业步骤调度（3.2–3.4）。多实例并行：步骤以条件更新（PENDING → RUNNING）领取，同一步骤只会被一个实例领取；
 * 每次领取生成新的执行令牌，租约过期（实例失联）后步骤重新排队，旧令牌的迟到结果被丢弃。
 * <p>领取时依次检查：路由（密级、外部处理规则、灰度、熔断）、配额（并发、日处理量）。没有可用提供方时步骤保持排队，
 * 作业标注“等待可用的模型”（例如组织未开启外部处理、只有云上模型时）。
 * <p>容量（4.5）：按优先级依次尝试候选提供方的并发名额（批量用途，不占用为页面调用预留的部分），首选满了就用下一个；
 * 都满了步骤稍后再试，作业标注“模型繁忙”；可选步骤繁忙等待超过上限时跳过并标记，空闲时可重新处理补上。
 * 被限流（429 或每分钟上限）不计入尝试次数，也不计入熔断：被限流的提供方冷却期间自然换到其他提供方。
 */
public class JobRunner {

    private static final Logger log = LoggerFactory.getLogger(JobRunner.class);
    private static final Duration LEASE_MARGIN = Duration.ofSeconds(30);

    record Claim(JobService.Job job, String stepId, String capability, Map<String, Object> params, Provider provider,
                 String runToken, int attempts, Map<String, Map<String, Object>> outputs) {
    }

    /** 领取时直接结束了步骤（可选步骤跳过）：没有要执行的，但作业有进展（后续步骤可以领取）。 */
    private static final Claim SKIPPED = new Claim(null, null, null, null, null, null, 0, null);

    private record Outcome(StepResult result, ModelCallException error, long durationMs) {
    }

    /** 本实例正在执行的步骤（不含投递给外部工作节点的）。 */
    private record Running(String jobId, String stepId, String orgId, Instant since) {
    }

    /** 执行令牌 → 正在执行的步骤：定时续租用。 */
    private final Map<String, Running> running = new ConcurrentHashMap<>();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final JobService jobs;
    private final Router router;
    private final CircuitBreakers breakers;
    private final QuotaService quotas;
    private final Capabilities capabilities;
    private final ModelProperties props;
    private final Clock clock;
    private final ExecutorService executor;
    private final Semaphore slots;
    private final CapacityGate gate;

    public JobRunner(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, JobService jobs, Router router,
                     CircuitBreakers breakers, QuotaService quotas, Capabilities capabilities, ModelProperties props,
                     Clock clock, CapacityGate gate) {
        this.gate = gate;
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.jobs = jobs;
        this.router = router;
        this.breakers = breakers;
        this.quotas = quotas;
        this.capabilities = capabilities;
        this.props = props;
        this.clock = clock;
        int threads = props.getScheduler().getThreads();
        this.executor = Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "model-step");
            t.setDaemon(true);
            return t;
        });
        this.slots = new Semaphore(threads);
    }

    @Scheduled(fixedDelayString = "${model.scheduler.tick-ms:1000}", initialDelayString = "${model.scheduler.tick-ms:1000}")
    public void tick() {
        if (!props.getScheduler().isEnabled()) {
            return;
        }
        try {
            runOnce(false);
        } catch (RuntimeException e) {
            log.warn("Scheduler tick failed: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${model.scheduler.lease-renew-interval-ms:30000}",
            initialDelayString = "${model.scheduler.lease-renew-interval-ms:30000}")
    public void renewTick() {
        if (!props.getScheduler().isEnabled()) {
            return;
        }
        renewLeases();
    }

    /**
     * 本实例执行的步骤续租：把租约延长到“现在 + 续租时长”，并延长占用的并发名额。
     * <p>领取时的租约只够调用一次模型（超时 + 余量），而一个步骤可能连续调用多次：例如翻译要译成两三种语言，
     * 长文分段、配图文字单独翻译，每次调用都可能用满超时。外部工作节点靠心跳续租，本实例执行的步骤由这里续租。
     * 执行超过总上限的不再续租：租约到期后重新排队，迟到的结果被丢弃。
     * @return 续租的步骤数
     */
    public int renewLeases() {
        Instant now = clock.instant();
        Instant until = now.plus(props.getScheduler().getLeaseRenew());
        Duration maxRun = props.getScheduler().getMaxRun();
        int renewed = 0;
        for (Map.Entry<String, Running> e : running.entrySet()) {
            String token = e.getKey();
            Running r = e.getValue();
            if (r.since().plus(maxRun).isBefore(now)) {
                continue;
            }
            try {
                Integer n = orgScope.call(r.orgId(), () -> tx.execute(s -> {
                    int u = jdbc.update("""
                            UPDATE me_job_step SET lease_until = greatest(lease_until, ?)
                            WHERE job_id = ? AND step_id = ? AND status = 'RUNNING' AND run_token = ?""",
                            Sql.ts(until), r.jobId(), r.stepId(), token);
                    if (u > 0) {
                        gate.extend(token, until);
                    }
                    return u;
                }));
                renewed += n == null ? 0 : n;
            } catch (RuntimeException ex) {
                log.warn("Cannot renew lease of step {}/{}: {}", r.jobId(), r.stepId(), ex.toString());
            }
        }
        return renewed;
    }

    /** 测试和运维用：在当前线程中反复执行，直到没有可执行的步骤。@return 执行的步骤数 */
    public int drain() {
        int total = 0;
        for (int i = 0; i < 1000; i++) {
            int n = runOnce(true);
            if (n == 0) {
                return total;
            }
            total += n;
        }
        return total;
    }

    /** @return 本轮领取的步骤数 */
    public int runOnce(boolean inline) {
        Instant now = clock.instant();
        int batch = props.getScheduler().getBatch();
        for (String[] r : due("SELECT job_id, step_id, org_id FROM me_stale_steps(?, ?)", now, batch)) {
            try {
                orgScope.run(r[2], () -> tx.executeWithoutResult(s -> expire(r[0], r[1])));
            } catch (RuntimeException e) {
                log.warn("Cannot requeue stale step {}/{}: {}", r[0], r[1], e.toString());
            }
        }
        now = clock.instant(); // 刚重新排队的步骤本轮即可领取
        int claimed = 0;
        int free = inline ? batch : Math.min(batch, slots.availablePermits());
        if (free == 0) {
            return 0;
        }
        for (String[] r : due("SELECT job_id, step_id, org_id FROM me_due_steps(?, ?)", now, free)) {
            if (!inline && !slots.tryAcquire()) {
                break;
            }
            Claim c;
            try {
                c = orgScope.call(r[2], () -> tx.execute(s -> claim(r[0], r[1])));
            } catch (RuntimeException e) {
                log.warn("Cannot claim step {}/{}: {}", r[0], r[1], e.toString());
                c = null;
            }
            if (c == null || c == SKIPPED) {
                if (!inline) {
                    slots.release();
                }
                claimed += c == SKIPPED ? 1 : 0;
                continue;
            }
            claimed++;
            Claim claim = c;
            if (inline) {
                execute(claim);
            } else {
                executor.execute(() -> {
                    try {
                        execute(claim);
                    } finally {
                        slots.release();
                    }
                });
            }
        }
        return claimed;
    }

    private List<String[]> due(String sql, Instant now, int max) {
        return orgScope.call(Orgs.PLATFORM, () -> jdbc.query(sql,
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}, Sql.ts(now), max));
    }

    // ---------- 领取 ----------

    private Claim claim(String jobId, String stepId) {
        Instant now = clock.instant();
        JobService.Job job = jobs.lockJob(jobId);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT capability, params::text AS params, attempts, failed_providers, optional, error_code FROM me_job_step
                WHERE job_id = ? AND step_id = ? AND status = 'PENDING' AND next_attempt_at <= ? FOR UPDATE""",
                jobId, stepId, Sql.ts(now));
        if (rows.isEmpty() || !Set.of("QUEUED", "RUNNING").contains(job.status())) {
            return null;
        }
        String capability = (String) rows.get(0).get("capability");
        Set<String> failed = new HashSet<>(arrayOf(rows.get(0).get("failed_providers")));
        boolean builtin = Capabilities.BUILTIN.contains(capability);

        Duration busyRetry = props.getCapacity().getBusyRetry();
        if (!builtin) {
            QuotaService.Verdict v = quotas.check(job.orgId(), capability, gate.orgRunning(job.orgId(), capability));
            if (v != QuotaService.Verdict.OK) {
                wait(job, stepId, v == QuotaService.Verdict.EXHAUSTED ? quotas.nextDay() : now.plus(busyRetry), "QUOTA");
                return null;
            }
        }
        List<Provider> candidates = router.candidates(new RouteRequest(capability, job.orgId(), job.classification(),
                job.assetId(), failed, Usage.PIPELINE), !builtin);
        if (candidates.isEmpty() && !failed.isEmpty()
                && ModelCallException.CONTENT_REJECTED.equals(rows.get(0).get("error_code"))) {
            // 每个可用的提供方都以内容审核拒绝了这段内容：重试没有意义（16.9）。可选步骤跳过，必需步骤失败并写明原因；
            // 之后接入能处理的提供方（如内网模型）时，重新处理即可
            boolean optional = Boolean.TRUE.equals(rows.get(0).get("optional"));
            jdbc.update("""
                    UPDATE me_job_step SET status = ?, output = ?, finished_at = ?, failed_providers = '{}',
                      error_msg = 'content rejected by every available provider'
                    WHERE job_id = ? AND step_id = ?""", optional ? "SKIPPED" : "FAILED",
                    optional ? Sql.jsonb(Map.of("skipped", ModelCallException.CONTENT_REJECTED)) : null, Sql.ts(now), jobId, stepId);
            jobs.advance(jobId);
            return SKIPPED;
        }
        if (candidates.isEmpty() && !failed.isEmpty()) {
            // 每个提供方都失败过一次：重新从头轮换
            jdbc.update("UPDATE me_job_step SET failed_providers = '{}' WHERE job_id = ? AND step_id = ?", jobId, stepId);
            candidates = router.candidates(new RouteRequest(capability, job.orgId(), job.classification(), job.assetId(), Set.of(),
                    Usage.PIPELINE), !builtin);
        }
        if (candidates.isEmpty() && Boolean.TRUE.equals(rows.get(0).get("optional"))) {
            // 可选步骤没有可用的提供方（未配置，或密级、外部处理规则不允许）：跳过，不让作业一直等待
            jdbc.update("""
                    UPDATE me_job_step SET status = 'SKIPPED', output = ?, finished_at = ?, error_code = NULL, error_msg = NULL
                    WHERE job_id = ? AND step_id = ?""", Sql.jsonb(Map.of("skipped", "NO_PROVIDER")), Sql.ts(now), jobId, stepId);
            jobs.advance(jobId);
            return SKIPPED;
        }
        // 按顺序尝试：先占并发名额，再问熔断器（半开时只放一个探测调用）；首选满了用下一个
        String token = Ids.ulid();
        Provider provider = null;
        Duration lease = null;
        boolean busy = false;
        for (Provider p : candidates) {
            Duration l = lease(p, job);
            if (!p.builtin() && !gate.tryAcquire(p, job.orgId(), capability, Usage.PIPELINE, token, now.plus(l))) {
                busy = true;
                continue;
            }
            if (!p.builtin() && !breakers.allow(p.id())) {
                gate.release(token);
                continue;
            }
            if (!p.builtin()) {
                gate.releaseOnRollback(token);
            }
            provider = p;
            lease = l;
            break;
        }
        if (provider == null && busy) {
            Instant since = jdbc.queryForObject("""
                    UPDATE me_job_step SET busy_since = coalesce(busy_since, ?) WHERE job_id = ? AND step_id = ? RETURNING busy_since""",
                    (rs, i) -> rs.getTimestamp(1).toInstant(), Sql.ts(now), jobId, stepId);
            if (Boolean.TRUE.equals(rows.get(0).get("optional"))
                    && !since.plus(props.getCapacity().getOptionalBusySkip()).isAfter(now)) {
                // 可选步骤（如摘要）长时间等不到模型：跳过并标记，空闲时可以重新处理补上
                jdbc.update("""
                        UPDATE me_job_step SET status = 'SKIPPED', output = ?, finished_at = ?, error_code = NULL, error_msg = NULL
                        WHERE job_id = ? AND step_id = ?""", Sql.jsonb(Map.of("skipped", "BUSY")), Sql.ts(now), jobId, stepId);
                jobs.advance(jobId);
                return SKIPPED;
            }
            wait(job, stepId, now.plus(busyRetry), "BUSY");
            return null;
        }
        if (provider == null) {
            wait(job, stepId, now.plus(props.getScheduler().getWaitRetry()), "NO_PROVIDER");
            return null;
        }
        int attempts = ((Number) rows.get(0).get("attempts")).intValue() + 1;
        jdbc.update("""
                UPDATE me_job_step SET status = 'RUNNING', provider_id = ?, model_name = ?, model_version = ?, network = ?,
                  attempts = ?, run_token = ?, lease_until = ?, started_at = ?, finished_at = NULL, busy_since = NULL
                WHERE job_id = ? AND step_id = ?""", provider.id(), provider.modelName(), provider.modelVersion(),
                provider.network(), attempts, token, Sql.ts(now.plus(lease)), Sql.ts(now), jobId, stepId);
        if ("QUEUED".equals(job.status()) || job.waitingReason() != null) {
            jdbc.update("""
                    UPDATE me_job SET status = 'RUNNING', started_at = coalesce(started_at, ?), waiting_reason = NULL,
                      version = version + 1 WHERE id = ?""", Sql.ts(now), jobId);
            jobs.taskEvent(jobs.load(jobId), null);
        }
        // 跳过的可选步骤也带输出（{"skipped": "NO_PROVIDER"}）：后续步骤据此区分“没有配置提供方”和“步骤失败”
        Map<String, Map<String, Object>> outputs = new LinkedHashMap<>();
        jdbc.query("""
                SELECT capability, output FROM me_job_step WHERE job_id = ? AND status IN ('SUCCEEDED', 'SKIPPED') AND output IS NOT NULL
                ORDER BY finished_at""", rs -> {
            outputs.put(rs.getString(1), Sql.map(rs, "output"));
        }, jobId);
        @SuppressWarnings("unchecked")
        Map<String, Object> params = parse((String) rows.get(0).get("params"));
        return new Claim(job, stepId, capability, params, provider, token, attempts, outputs);
    }

    /** 租约：超时 + 余量；有每分钟上限的提供方再加上可能的等待。 */
    private Duration lease(Provider p, JobService.Job job) {
        Duration l = capabilities.timeout(p, job.durationMs()).plus(LEASE_MARGIN);
        return p.rpmLimit() != null || p.tpmLimit() != null ? l.plus(props.getCapacity().getPacingWait()) : l;
    }

    private void wait(JobService.Job job, String stepId, Instant until, String reason) {
        jdbc.update("UPDATE me_job_step SET next_attempt_at = ? WHERE job_id = ? AND step_id = ?", Sql.ts(until), job.id(), stepId);
        if (!reason.equals(job.waitingReason())) {
            jdbc.update("UPDATE me_job SET waiting_reason = ?, version = version + 1 WHERE id = ?", reason, job.id());
            jobs.taskEvent(jobs.load(job.id()), null);
        }
    }

    // ---------- 执行 ----------

    /** 已成功步骤的提供方、模型、网络（写入机器结果的处理记录；写入步骤本身不算）。 */
    private List<Map<String, Object>> history(String jobId) {
        return jdbc.query("""
                SELECT s.step_id, s.capability, p.name AS provider, s.model_name, s.network FROM me_job_step s
                LEFT JOIN me_provider p ON p.id = s.provider_id
                WHERE s.job_id = ? AND s.status = 'SUCCEEDED' AND s.network IS NOT NULL AND s.step_id <> ?
                ORDER BY s.finished_at""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("step", rs.getString("step_id"));
            m.put("capability", rs.getString("capability"));
            m.put("provider", rs.getString("provider"));
            m.put("model", rs.getString("model_name"));
            m.put("network", rs.getString("network"));
            return m;
        }, jobId, com.basira.model.pipeline.PipelineDef.STORE_STEP);
    }

    private void execute(Claim c) {
        JobService.Job j = c.job();
        StepContext ctx = new StepContext(j.id(), j.orgId(), j.assetId(), j.sourceType(), j.mimeType(), j.language(),
                j.durationMs(), j.classification(), j.ontologyVersion(), j.pipelineCode(), j.pipelineVersion(), c.params(),
                c.outputs(), com.basira.model.pipeline.PipelineDef.STORE_STEP.equals(c.stepId())
                        ? orgScope.call(j.orgId(), () -> history(j.id())) : List.of());
        if ("WORKER".equals(c.provider().kind())) {
            dispatch(c, ctx);
            return;
        }
        running.put(c.runToken(), new Running(j.id(), c.stepId(), j.orgId(), clock.instant()));
        try {
            runInProcess(c, ctx);
        } finally {
            running.remove(c.runToken());
        }
    }

    /** 在本实例中执行步骤并记录结果；执行期间由 {@link #renewLeases()} 续租。 */
    private void runInProcess(Claim c, StepContext ctx) {
        JobService.Job j = c.job();
        long start = System.nanoTime();
        Outcome outcome;
        try {
            StepResult r = orgScope.call(j.orgId(), () -> ProviderLimiter.withMaxWait(props.getCapacity().getPacingWait(),
                    () -> capabilities.run(c.capability(), c.provider(), ctx)));
            outcome = new Outcome(r, null, (System.nanoTime() - start) / 1_000_000);
        } catch (ModelCallException e) {
            outcome = new Outcome(null, e, (System.nanoTime() - start) / 1_000_000);
        } catch (BasiraException e) {
            // 依赖的服务（数据服务、业务服务）不可用：重试，不计入提供方熔断
            outcome = new Outcome(null, new ModelCallException(e.errorCode().code(), "dependency", true, false),
                    (System.nanoTime() - start) / 1_000_000);
        } catch (RuntimeException e) {
            log.warn("Step {}/{} failed unexpectedly", j.id(), c.stepId(), e);
            outcome = new Outcome(null, new ModelCallException("INTERNAL", e.getClass().getSimpleName(), true, false),
                    (System.nanoTime() - start) / 1_000_000);
        }
        Outcome o = outcome;
        Boolean accepted;
        try {
            accepted = orgScope.call(j.orgId(), () -> tx.execute(s -> complete(c, o)));
        } catch (RuntimeException e) {
            // 结果没能保存：租约到期后步骤重新执行
            log.warn("Cannot record result of step {}/{}: {}", j.id(), c.stepId(), e.toString());
            return;
        }
        if (Boolean.TRUE.equals(accepted) && !c.provider().builtin()) {
            if (o.error() == null) {
                breakers.success(c.provider().id());
            } else if (o.error().countsAgainstProvider()) {
                breakers.failure(c.provider().id());
            }
        }
    }

    private Boolean complete(Claim c, Outcome o) {
        Instant now = clock.instant();
        String jobId = c.job().id();
        gate.release(c.runToken());
        jobs.lockJob(jobId);
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT status, run_token FROM me_job_step WHERE job_id = ? AND step_id = ? FOR UPDATE""", jobId, c.stepId());
        if (rows.isEmpty() || !"RUNNING".equals(rows.get(0).get("status")) || !c.runToken().equals(rows.get(0).get("run_token"))) {
            log.info("Discarded late result of step {}/{}", jobId, c.stepId());
            return false;
        }
        if (!c.provider().builtin()) {
            String outcome = o.error() == null ? "OK" : "INVALID_OUTPUT".equals(o.error().code()) ? "INVALID"
                    : o.error().rateLimited() ? "THROTTLED" : "ERROR";
            quotas.record(c.job().orgId(), c.capability(), c.provider().id(), c.provider().network(), jobId,
                    o.result() == null ? 0 : o.result().units(), o.durationMs(), outcome);
        }
        if (o.error() == null) {
            StepResult r = o.result();
            jdbc.update("""
                    UPDATE me_job_step SET status = ?, output = ?, metrics = ?, prompt_version = ?, finished_at = ?,
                      lease_until = NULL, run_token = NULL, error_code = NULL, error_msg = NULL
                    WHERE job_id = ? AND step_id = ?""", r.skipped() ? "SKIPPED" : "SUCCEEDED", Sql.jsonb(r.output()),
                    Sql.jsonb(r.metrics()), r.promptVersion(), Sql.ts(now), jobId, c.stepId());
        } else if (o.error().contentRejected()) {
            // 内容审核拒绝：排除该提供方、不算一次尝试，立即换下一个；都拒绝时由领取时判定（16.9）
            jdbc.update("""
                    UPDATE me_job_step SET status = 'PENDING', next_attempt_at = ?, lease_until = NULL, run_token = NULL,
                      attempts = greatest(0, attempts - 1), failed_providers = array_append(failed_providers, ?::varchar),
                      error_code = ?, error_msg = ?
                    WHERE job_id = ? AND step_id = ?""", Sql.ts(now), c.provider().id(), ModelCallException.CONTENT_REJECTED,
                    cut(o.error().getMessage(), 500), jobId, c.stepId());
        } else if (o.error().rateLimited()) {
            // 被限流：不算一次尝试、不排除该提供方（冷却期间自然换到其他提供方），立即重新排队
            jdbc.update("""
                    UPDATE me_job_step SET status = 'PENDING', next_attempt_at = ?, lease_until = NULL, run_token = NULL,
                      attempts = greatest(0, attempts - 1), error_code = ?, error_msg = NULL
                    WHERE job_id = ? AND step_id = ?""", Sql.ts(now), ModelCallException.RATE_LIMITED, jobId, c.stepId());
        } else {
            ModelCallException e = o.error();
            boolean retry = e.retryable() && c.attempts() < props.getScheduler().getMaxAttempts();
            Duration backoff = props.getScheduler().getRetryBase().multipliedBy(1L << Math.min(10, c.attempts() - 1));
            jdbc.update("""
                    UPDATE me_job_step SET status = ?, next_attempt_at = ?, lease_until = NULL, run_token = NULL,
                      failed_providers = CASE WHEN ? THEN array_append(failed_providers, ?::varchar) ELSE failed_providers END,
                      error_code = ?, error_msg = ?, finished_at = ?
                    WHERE job_id = ? AND step_id = ?""", retry ? "PENDING" : "FAILED", Sql.ts(now.plus(backoff)),
                    e.retryable(), c.provider().id(), cut(e.code(), 32), cut(e.getMessage(), 500),
                    retry ? null : Sql.ts(now), jobId, c.stepId());
        }
        jobs.advance(jobId);
        JobService.Job after = jobs.load(jobId);
        if (Set.of("QUEUED", "RUNNING").contains(after.status())) {
            jobs.taskEvent(after, null);
        }
        return true;
    }

    // ---------- 外部工作节点（第 14 章：WORKER 提供方） ----------

    public static final String WORK_TOPIC_PREFIX = "me.work.";

    private com.basira.sdk.event.EventPublisher events;
    private com.basira.model.provider.ProviderRepository providers;

    public void setWorkers(com.basira.sdk.event.EventPublisher events, com.basira.model.provider.ProviderRepository providers) {
        this.events = events;
        this.providers = providers;
    }

    /**
     * 投递给工作节点：消息写入 {@code me.work.<能力>}（发件箱，与步骤状态同一事务提交）。工作节点在租约内回传结果，
     * 期间按 {@code heartbeat_interval_s} 发心跳续租；失联时租约过期，步骤重新排队并以新的执行令牌再次投递。
     */
    private void dispatch(Claim c, StepContext ctx) {
        if (events == null) {
            throw new IllegalStateException("Worker dispatch is not configured");
        }
        JobService.Job j = c.job();
        try {
            orgScope.run(j.orgId(), () -> tx.executeWithoutResult(s -> {
                List<Object> lease = jdbc.queryForList("""
                        SELECT lease_until FROM me_job_step WHERE job_id = ? AND step_id = ? AND status = 'RUNNING' AND run_token = ?""",
                        Object.class, j.id(), c.stepId(), c.runToken());
                if (lease.isEmpty()) {
                    return;
                }
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("job_id", j.id());
                item.put("step_id", c.stepId());
                item.put("run_token", c.runToken());
                item.put("attempt", c.attempts());
                item.put("capability", c.capability());
                item.put("provider_id", c.provider().id());
                item.put("model_name", c.provider().modelName());
                item.put("model_version", c.provider().modelVersion());
                item.put("org_id", j.orgId());
                item.put("asset_id", j.assetId());
                item.put("source_type", j.sourceType());
                item.put("mime_type", j.mimeType());
                item.put("language", j.language());
                item.put("duration_ms", j.durationMs());
                item.put("classification", j.classification());
                item.put("params", c.params());
                item.put("inputs", c.outputs());
                item.put("lease_until", String.valueOf(lease.get(0)));
                item.put("heartbeat_interval_s", props.getWorker().getHeartbeatInterval().toSeconds());
                events.publish(WORK_TOPIC_PREFIX + c.capability(), c.stepId(), "me.work.requested", item);
            }));
        } catch (RuntimeException e) {
            // 没能投递：租约到期后重新排队
            log.warn("Cannot dispatch step {}/{} to workers: {}", j.id(), c.stepId(), e.toString());
        }
    }

    /** 工作节点心跳：执行令牌仍有效时把租约延长到“现在 + 心跳租约”。@return 是否继续执行 */
    public boolean heartbeat(String jobId, String stepId, String runToken, String workerId) {
        Instant now = clock.instant();
        Instant until = now.plus(props.getWorker().getHeartbeatLease());
        Integer n = tx.execute(s -> {
            int u = jdbc.update("""
                    UPDATE me_job_step SET lease_until = greatest(lease_until, ?), worker_id = ?
                    WHERE job_id = ? AND step_id = ? AND status = 'RUNNING' AND run_token = ?""",
                    Sql.ts(until), workerId, jobId, stepId, runToken);
            if (u > 0) {
                gate.extend(runToken, until);
            }
            return u;
        });
        return n != null && n > 0;
    }

    /**
     * 工作节点回传结果：{@code {run_token, worker_id, output, units, metrics}} 或 {@code {run_token, error: {code, message,
     * retryable}}}。令牌已失效（租约过期后重新投递，或作业已取消）的迟到结果被丢弃。@return 是否被接受
     */
    @SuppressWarnings("unchecked")
    public boolean workerResult(String jobId, String stepId, Map<String, Object> body) {
        String runToken = String.valueOf(body.get("run_token"));
        Claim c = tx.execute(s -> {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT capability, provider_id, attempts, run_token, status FROM me_job_step WHERE job_id = ? AND step_id = ?""",
                    jobId, stepId);
            if (rows.isEmpty()) {
                return null;
            }
            Map<String, Object> r = rows.get(0);
            String capability = (String) r.get("capability");
            Provider provider = providers.forCapability(capability).stream()
                    .filter(p -> p.id().equals(r.get("provider_id"))).findFirst().orElse(null);
            if (provider == null || !"WORKER".equals(provider.kind())) {
                return null;
            }
            return new Claim(jobs.load(jobId), stepId, capability, Map.of(), provider, runToken,
                    ((Number) r.get("attempts")).intValue(), Map.of());
        });
        if (c == null) {
            return false;
        }
        Outcome o;
        if (body.get("error") instanceof Map<?, ?> err) {
            Object code = err.get("code");
            o = new Outcome(null, new ModelCallException(code == null ? "WORKER_ERROR" : cut(code.toString(), 32),
                    err.get("message") == null ? "worker error" : err.get("message").toString(),
                    !Boolean.FALSE.equals(err.get("retryable")), true), num(body.get("duration_ms")));
        } else if (body.get("output") instanceof Map<?, ?> out) {
            o = new Outcome(StepResult.of((Map<String, Object>) out, num(body.get("units")),
                    body.get("metrics") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of(), null), null,
                    num(body.get("duration_ms")));
        } else {
            o = new Outcome(null, ModelCallException.invalidOutput("worker result has neither output nor error"),
                    num(body.get("duration_ms")));
        }
        Boolean accepted = tx.execute(s -> complete(c, o));
        if (Boolean.TRUE.equals(accepted)) {
            if (o.error() == null) {
                breakers.success(c.provider().id());
            } else if (o.error().countsAgainstProvider()) {
                breakers.failure(c.provider().id());
            }
        }
        return Boolean.TRUE.equals(accepted);
    }

    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0;
    }

    /** 租约过期：执行实例失联或超时。还有尝试次数时重新排队，否则失败。 */
    private void expire(String jobId, String stepId) {
        Instant now = clock.instant();
        jobs.lockJob(jobId);
        List<Integer> attempts = new java.util.ArrayList<>();
        jdbc.query("""
                SELECT attempts, run_token FROM me_job_step WHERE job_id = ? AND step_id = ? AND status = 'RUNNING' AND lease_until < ?
                FOR UPDATE""", rs -> {
            attempts.add(rs.getInt(1));
            gate.release(rs.getString(2));
        }, jobId, stepId, Sql.ts(now));
        if (attempts.isEmpty()) {
            return;
        }
        boolean retry = attempts.get(0) < props.getScheduler().getMaxAttempts();
        jdbc.update("""
                UPDATE me_job_step SET status = ?, next_attempt_at = ?, lease_until = NULL, run_token = NULL,
                  error_code = 'LEASE_EXPIRED', finished_at = ? WHERE job_id = ? AND step_id = ?""",
                retry ? "PENDING" : "FAILED", Sql.ts(now), retry ? null : Sql.ts(now), jobId, stepId);
        jobs.advance(jobId);
    }

    private static List<String> arrayOf(Object v) {
        try {
            if (v instanceof java.sql.Array a) {
                return List.of((String[]) a.getArray());
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException(e);
        }
        return List.of();
    }

    private static Map<String, Object> parse(String s) {
        try {
            return s == null ? Map.of() : new com.fasterxml.jackson.databind.ObjectMapper().readValue(s,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    public void shutdown() {
        executor.shutdownNow();
    }
}
