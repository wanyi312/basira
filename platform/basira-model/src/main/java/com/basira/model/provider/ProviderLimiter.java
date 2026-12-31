package com.basira.model.provider;

import com.basira.model.config.ModelProperties;
import com.basira.model.support.Sql;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 云服务限流的处理（《模型引擎服务详细设计》4.5）：
 * <ul>
 *   <li>每分钟请求数、令牌数上限：每次调用前在数据库里按分钟计数（多实例共享）；超过时等到下一分钟，
 *       超过本次允许的等待时间（批量处理约 1 分钟、页面调用几秒）则按“被限流”处理；</li>
 *   <li>云服务返回 429：按 Retry-After 冷却（期间不发放并发名额），并把该提供方的有效并发减半；
 *       之后每次成功调用、且距上次调整超过 {@code raise-interval} 时加 1，直到恢复配置值；</li>
 *   <li>被限流不计入熔断，不算作提供方故障。</li>
 * </ul>
 * 计数用单独的短事务，不占用调用方的事务。
 */
public class ProviderLimiter {

    private static final Logger log = LoggerFactory.getLogger(ProviderLimiter.class);
    private static final ThreadLocal<Duration> MAX_WAIT = new ThreadLocal<>();
    /** 同一时刻多个并发调用同时收到 429 时只减半一次。 */
    private static final Duration THROTTLE_DEDUP = Duration.ofSeconds(2);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate fresh;
    private final ModelProperties.Capacity props;
    private final Clock clock;
    /** 本实例知道的处于下调状态的提供方（避免每次成功调用都写数据库）。 */
    private final Set<String> degraded = ConcurrentHashMap.newKeySet();
    private volatile long degradedLoadedAt;

    public ProviderLimiter(JdbcTemplate jdbc, TransactionTemplate fresh, ModelProperties.Capacity props, Clock clock) {
        this.jdbc = jdbc;
        this.fresh = fresh;
        this.props = props;
        this.clock = clock;
    }

    /** 在给定的最长等待时间内执行（每分钟上限的等待）。 */
    public static <T> T withMaxWait(Duration wait, Supplier<T> body) {
        Duration prev = MAX_WAIT.get();
        MAX_WAIT.set(wait);
        try {
            return body.get();
        } finally {
            if (prev == null) {
                MAX_WAIT.remove();
            } else {
                MAX_WAIT.set(prev);
            }
        }
    }

    /** 调用前：占用本分钟的一个请求数。达到上限时等待到下一分钟，等不了则抛出“被限流”。 */
    public void pace(Provider p) {
        if (p.rpmLimit() == null && p.tpmLimit() == null) {
            return;
        }
        Duration max = MAX_WAIT.get() == null ? props.getInteractiveWait() : MAX_WAIT.get();
        long deadline = System.nanoTime() + max.toNanos();
        while (true) {
            Instant minute = clock.instant().truncatedTo(ChronoUnit.MINUTES);
            Integer n = fresh.execute(s -> jdbc.update("""
                    INSERT INTO me_provider_minute AS m (provider_id, minute, requests, tokens) VALUES (?, ?, 1, 0)
                    ON CONFLICT (provider_id, minute) DO UPDATE SET requests = m.requests + 1
                    WHERE (?::int IS NULL OR m.requests < ?::int) AND (?::bigint IS NULL OR m.tokens < ?::bigint)""",
                    p.id(), Sql.ts(minute), p.rpmLimit(), p.rpmLimit(), p.tpmLimit(), p.tpmLimit()));
            if (n != null && n > 0) {
                return;
            }
            Duration untilNext = Duration.between(clock.instant(), minute.plus(1, ChronoUnit.MINUTES)).plusMillis(50);
            long left = deadline - System.nanoTime();
            if (untilNext.toNanos() > left) {
                throw ModelCallException.rateLimited("per-minute limit reached", untilNext);
            }
            try {
                Thread.sleep(Math.max(1, untilNext.toMillis()));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw ModelCallException.provider("INTERRUPTED", "interrupted");
            }
        }
    }

    /** 调用成功：记入令牌数；处于下调状态时逐步恢复有效并发。 */
    public void succeeded(Provider p, long tokens) {
        try {
            if (p.tpmLimit() != null && tokens > 0) {
                Instant minute = clock.instant().truncatedTo(ChronoUnit.MINUTES);
                fresh.executeWithoutResult(s -> jdbc.update("""
                        INSERT INTO me_provider_minute AS m (provider_id, minute, requests, tokens) VALUES (?, ?, 0, ?)
                        ON CONFLICT (provider_id, minute) DO UPDATE SET tokens = m.tokens + excluded.tokens""",
                        p.id(), Sql.ts(minute), tokens));
            }
            if (isDegraded(p.id())) {
                Instant now = clock.instant();
                Instant before = now.minus(props.getRaiseInterval());
                fresh.executeWithoutResult(s -> jdbc.update("""
                        UPDATE me_provider_runtime SET last_raise_at = ?,
                          effective_concurrency = CASE WHEN effective_concurrency + 1 >= ? THEN NULL ELSE effective_concurrency + 1 END
                        WHERE provider_id = ? AND effective_concurrency IS NOT NULL
                          AND greatest(last_raise_at, last_throttled_at) < ?""",
                        Sql.ts(now), p.concurrency(), p.id(), Sql.ts(before)));
            }
        } catch (RuntimeException e) {
            log.warn("Cannot update limiter state of {}: {}", p.id(), e.toString());
        }
    }

    /** 云服务返回 429：冷却并把有效并发减半。 */
    public void throttled(Provider p, Duration retryAfter) {
        Duration cool = retryAfter == null ? props.getDefaultRetryAfter() : retryAfter;
        if (cool.compareTo(props.getMaxCooldown()) > 0) {
            cool = props.getMaxCooldown();
        }
        Instant now = clock.instant();
        Instant until = now.plus(cool);
        try {
            fresh.executeWithoutResult(s -> jdbc.update("""
                    INSERT INTO me_provider_runtime AS r (provider_id, effective_concurrency, cooldown_until, throttled_total, last_throttled_at)
                    VALUES (?, greatest(1, ? / 2), ?, 1, ?)
                    ON CONFLICT (provider_id) DO UPDATE SET
                      effective_concurrency = CASE WHEN r.last_throttled_at > ? THEN r.effective_concurrency
                        ELSE greatest(1, least(coalesce(r.effective_concurrency, ?), ?) / 2) END,
                      cooldown_until = greatest(coalesce(r.cooldown_until, '-infinity'), excluded.cooldown_until),
                      throttled_total = r.throttled_total + 1, last_throttled_at = excluded.last_throttled_at""",
                    p.id(), p.concurrency(), Sql.ts(until), Sql.ts(now), Sql.ts(now.minus(THROTTLE_DEDUP)),
                    p.concurrency(), p.concurrency()));
            degraded.add(p.id());
        } catch (RuntimeException e) {
            log.warn("Cannot record throttling of {}: {}", p.id(), e.toString());
        }
    }

    /** 修改提供方配置后恢复正常状态。 */
    public void reset(String providerId) {
        jdbc.update("""
                UPDATE me_provider_runtime SET effective_concurrency = NULL, cooldown_until = NULL WHERE provider_id = ?""",
                providerId);
        degraded.remove(providerId);
    }

    private boolean isDegraded(String id) {
        long now = System.currentTimeMillis();
        if (now - degradedLoadedAt > 10_000) {
            degradedLoadedAt = now;
            degraded.clear();
            degraded.addAll(jdbc.queryForList(
                    "SELECT provider_id FROM me_provider_runtime WHERE effective_concurrency IS NOT NULL", String.class));
        }
        return degraded.contains(id);
    }
}
