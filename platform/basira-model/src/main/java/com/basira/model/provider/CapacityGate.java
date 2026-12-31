package com.basira.model.provider;

import com.basira.model.config.ModelProperties;
import com.basira.model.support.Sql;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 提供方并发名额（《模型引擎服务详细设计》4.5）。名额记在数据库里，所有实例共享计数；每个提供方加一把事务级咨询锁，
 * 判断和占用在同一事务内完成。
 * <ul>
 *   <li>上限 = min(配置的并发, 被限流后临时下调的并发)；冷却期内（刚被限流）不发放名额；</li>
 *   <li>用途为 ALL 的提供方为页面调用预留一部分名额（默认 20%，至少 1 个；上限为 1 时不预留）：
 *       批量处理最多占到“上限 − 预留”，页面调用可以用满；</li>
 *   <li>名额带过期时间：作业步骤的名额与租约同时到期、随心跳续期；实例失联时到期自动释放。</li>
 * </ul>
 * 占用在单独的短事务中完成并立即提交（每次只持有一个提供方的锁）；调用方事务回滚时由调用方释放（{@link #releaseOnRollback}）。
 */
public class CapacityGate {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ModelProperties.Capacity props;
    private final Clock clock;

    public CapacityGate(JdbcTemplate jdbc, TransactionTemplate tx, ModelProperties.Capacity props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    /** 一个提供方的运行状态（管理台展示）。 */
    public record Load(int running, int pipeline, int interactive, int limit, Integer effective, Instant cooldownUntil,
                       long throttledTotal) {
    }

    /** @return 是否占到名额 */
    public boolean tryAcquire(Provider p, String orgId, String capability, Usage usage, String token, Instant expires) {
        Boolean ok = tx.execute(s -> {
            Instant now = clock.instant();
            jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", "me-slot:" + p.id());
            jdbc.update("DELETE FROM me_provider_slot WHERE provider_id = ? AND expires_at < ?", p.id(), Sql.ts(now));
            Map<String, Object> c = jdbc.queryForMap("""
                    SELECT count(*) AS total, count(*) FILTER (WHERE usage = 'PIPELINE') AS pipeline
                    FROM me_provider_slot WHERE provider_id = ?""", p.id());
            int total = ((Number) c.get("total")).intValue();
            int pipeline = ((Number) c.get("pipeline")).intValue();
            List<Map<String, Object>> rt = jdbc.queryForList(
                    "SELECT effective_concurrency, cooldown_until FROM me_provider_runtime WHERE provider_id = ?", p.id());
            Integer effective = null;
            if (!rt.isEmpty()) {
                if (rt.get(0).get("cooldown_until") instanceof Timestamp t && t.toInstant().isAfter(now)) {
                    return false;
                }
                effective = rt.get(0).get("effective_concurrency") instanceof Number n ? n.intValue() : null;
            }
            int limit = limit(p, effective);
            boolean allowed = usage == Usage.PIPELINE
                    ? pipeline < limit - reserved(p, limit) && total < limit
                    : total < limit;
            if (allowed) {
                jdbc.update("""
                        INSERT INTO me_provider_slot (token, provider_id, org_id, capability, usage, acquired_at, expires_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?)""", token, p.id(), orgId, capability, usage.name(), Sql.ts(now),
                        Sql.ts(expires));
            }
            return allowed;
        });
        return Boolean.TRUE.equals(ok);
    }

    /** 选中的提供方和占用的名额。 */
    public record Pick(Provider provider, String token) {
    }

    /**
     * 同步调用选提供方：按顺序为一个尚未试过的提供方占名额并通过熔断检查。所有候选都满（或组织并发已满）时每 200 毫秒重试一次，
     * 直到 {@code deadlineNanos}，仍没有名额则返回 ME-LIMIT-0002（模型繁忙）。
     * @param tried 已试过的提供方（选中的会加入）
     * @param breakers 为空时不检查熔断（评测指定了提供方）
     * @return 选中的；null 表示没有可试的提供方（都试过、或熔断）
     */
    public Pick pick(List<Provider> candidates, java.util.Set<String> tried, String orgId, String capability, Usage usage,
                     int orgMaxConcurrency, CircuitBreakers breakers, java.util.function.Function<Provider, java.time.Duration> ttl,
                     long deadlineNanos) {
        while (true) {
            boolean waiting = false;
            if (orgRunning(orgId, capability) >= orgMaxConcurrency) {
                waiting = true;
            } else {
                for (Provider p : candidates) {
                    if (p.builtin() || tried.contains(p.id())) {
                        continue;
                    }
                    String token = com.basira.sdk.core.id.Ids.ulid();
                    if (!tryAcquire(p, orgId, capability, usage, token, clock.instant().plus(ttl.apply(p)))) {
                        waiting = true;
                        continue;
                    }
                    tried.add(p.id());
                    if (breakers != null && !breakers.allow(p.id())) {
                        release(token);
                        continue;
                    }
                    return new Pick(p, token);
                }
            }
            if (!waiting) {
                return null;
            }
            if (System.nanoTime() >= deadlineNanos) {
                throw new com.basira.sdk.core.error.BasiraException(com.basira.model.domain.ModelErrors.BUSY);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new com.basira.sdk.core.error.BasiraException(com.basira.model.domain.ModelErrors.BUSY);
            }
        }
    }

    /** 当前事务回滚时释放名额（作业领取：步骤没有改为执行中，名额不能留着）。 */
    public void releaseOnRollback(String token) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            if (status != STATUS_COMMITTED) {
                                tx.executeWithoutResult(s -> release(token));
                            }
                        }
                    });
        }
    }

    public void release(String token) {
        if (token != null) {
            jdbc.update("DELETE FROM me_provider_slot WHERE token = ?", token);
        }
    }

    /** 续期（作业步骤的心跳）。 */
    public void extend(String token, Instant until) {
        jdbc.update("UPDATE me_provider_slot SET expires_at = greatest(expires_at, ?) WHERE token = ?", Sql.ts(until), token);
    }

    /** 某组织某能力正在执行的调用数（组织并发配额）。 */
    public int orgRunning(String orgId, String capability) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM me_provider_slot WHERE org_id = ? AND capability = ? AND expires_at >= ?""",
                Integer.class, orgId, capability, Sql.ts(clock.instant()));
        return n == null ? 0 : n;
    }

    /** 各提供方当前的运行状态。 */
    public Map<String, Load> loads(List<Provider> providers) {
        Instant now = clock.instant();
        Map<String, int[]> counts = new HashMap<>();
        jdbc.query("""
                SELECT provider_id, count(*) FILTER (WHERE usage = 'PIPELINE'), count(*) FILTER (WHERE usage = 'INTERACTIVE')
                FROM me_provider_slot WHERE expires_at >= ? GROUP BY provider_id""",
                rs -> {
                    counts.put(rs.getString(1), new int[] {rs.getInt(2), rs.getInt(3)});
                }, Sql.ts(now));
        Map<String, Object[]> runtime = new HashMap<>();
        jdbc.query("SELECT provider_id, effective_concurrency, cooldown_until, throttled_total FROM me_provider_runtime", rs -> {
            Object e = rs.getObject(2);
            Timestamp t = rs.getTimestamp(3);
            runtime.put(rs.getString(1), new Object[] {e == null ? null : ((Number) e).intValue(), t == null ? null : t.toInstant(),
                    rs.getLong(4)});
        });
        Map<String, Load> out = new HashMap<>();
        for (Provider p : providers) {
            int[] c = counts.getOrDefault(p.id(), new int[2]);
            Object[] r = runtime.get(p.id());
            Integer effective = null;
            Instant cooldown = null;
            long throttled = 0;
            if (r != null) {
                effective = (Integer) r[0];
                cooldown = r[1] instanceof Instant i && i.isAfter(now) ? i : null;
                throttled = (Long) r[2];
            }
            out.put(p.id(), new Load(c[0] + c[1], c[0], c[1], limit(p, effective), effective, cooldown, throttled));
        }
        return out;
    }

    static int limit(Provider p, Integer effective) {
        return effective == null ? p.concurrency() : Math.max(1, Math.min(p.concurrency(), effective));
    }

    /** 为页面调用预留的名额数。 */
    int reserved(Provider p, int limit) {
        if (!"ALL".equals(p.usage()) || limit < 2) {
            return 0;
        }
        return Math.max(1, limit * props.getInteractiveReservePercent() / 100);
    }
}
