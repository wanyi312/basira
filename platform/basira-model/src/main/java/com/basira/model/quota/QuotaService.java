package com.basira.model.quota;

import com.basira.model.config.ModelProperties;
import com.basira.model.domain.ModelErrors;
import com.basira.model.support.Sql;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.event.EventPublisher;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 配额与用量（4.4）。按组织、能力：每分钟并发（同时执行的步骤数）、每日处理量（令牌数、音频秒数）。
 * 日界按 UTC 计算。公共数据的处理计入 PUBLIC 的配额。在调用方的组织上下文和事务中执行。
 */
public class QuotaService {

    private static final Pattern ORG = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    public record Limits(int maxConcurrency, long dailyLimit) {
    }

    public enum Verdict { OK, BUSY, EXHAUSTED }

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final ModelProperties props;
    private final Clock clock;

    public QuotaService(JdbcTemplate jdbc, EventPublisher events, ModelProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.props = props;
        this.clock = clock;
    }

    public Limits limits(String orgId, String capability) {
        return jdbc.query("SELECT max_concurrency, daily_limit FROM me_quota WHERE org_id = ? AND capability = ?",
                        (rs, i) -> new Limits(rs.getInt(1), rs.getLong(2)), orgId, capability).stream().findFirst()
                .orElse(new Limits(props.getQuota().getDefaultConcurrency(), props.getQuota().getDefaultDailyLimit()));
    }

    public long usedToday(String orgId, String capability) {
        Long used = jdbc.queryForObject("SELECT coalesce(sum(units), 0) FROM me_usage WHERE org_id = ? AND capability = ? AND at >= ?",
                Long.class, orgId, capability, Sql.ts(startOfDay()));
        return used == null ? 0 : used;
    }

    /** 异步步骤派发前检查。{@code running} 为该组织该能力正在执行的步骤数。 */
    public Verdict check(String orgId, String capability, int running) {
        Limits l = limits(orgId, capability);
        if (usedToday(orgId, capability) >= l.dailyLimit()) {
            exhausted(orgId, capability);
            return Verdict.EXHAUSTED;
        }
        return running >= l.maxConcurrency() ? Verdict.BUSY : Verdict.OK;
    }

    /** 同步调用：超过每日处理量时返回 ME-LIMIT-0001。 */
    public void requireDaily(String orgId, String capability) {
        if (usedToday(orgId, capability) >= limits(orgId, capability).dailyLimit()) {
            exhausted(orgId, capability);
            throw new BasiraException(ModelErrors.QUOTA);
        }
    }

    public Instant startOfDay() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    public Instant nextDay() {
        return startOfDay().plusSeconds(86_400);
    }

    /** 每个组织、能力每天只通知一次。 */
    private void exhausted(String orgId, String capability) {
        int inserted = jdbc.update("""
                INSERT INTO me_quota_notice (org_id, capability, day) VALUES (?, ?, ?) ON CONFLICT DO NOTHING""",
                orgId, capability, java.sql.Date.valueOf(LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC)));
        if (inserted > 0) {
            events.publish(com.basira.model.job.JobService.TOPIC, orgId, "me.quota.exhausted",
                    Map.of("org_id", orgId, "capability", capability));
        }
    }

    public void record(String orgId, String capability, String providerId, String network, String jobId, long units,
                       long durationMs, String outcome) {
        jdbc.update("""
                INSERT INTO me_usage (org_id, capability, provider_id, network, job_id, units, duration_ms, outcome, at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", orgId, capability, providerId, network, jobId, Math.max(0, units),
                (int) Math.min(Integer.MAX_VALUE, durationMs), outcome, Sql.ts(clock.instant()));
    }

    // ---------- 管理 ----------

    public List<Map<String, Object>> list() {
        return jdbc.query("SELECT * FROM me_quota ORDER BY capability", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("org_id", rs.getString("org_id"));
            m.put("capability", rs.getString("capability"));
            m.put("max_concurrency", rs.getInt("max_concurrency"));
            m.put("daily_limit", rs.getLong("daily_limit"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            return m;
        });
    }

    public Map<String, Object> put(String orgId, String capability, Map<String, Object> body, String actor) {
        if (orgId == null || !ORG.matcher(orgId).matches() || capability == null || capability.length() > 32) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", "org_id/capability"));
        }
        if (!(body.get("max_concurrency") instanceof Number c) || c.intValue() < 1 || c.intValue() > 10_000
                || !(body.get("daily_limit") instanceof Number d) || d.longValue() < 0) {
            throw new BasiraException(ModelErrors.BAD_REQUEST, Msg.of("me.field", "max_concurrency/daily_limit"));
        }
        jdbc.update("""
                INSERT INTO me_quota (org_id, capability, max_concurrency, daily_limit, updated_at, updated_by)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (org_id, capability) DO UPDATE SET max_concurrency = excluded.max_concurrency,
                  daily_limit = excluded.daily_limit, updated_at = excluded.updated_at, updated_by = excluded.updated_by""",
                orgId, capability, c.intValue(), d.longValue(), Sql.ts(clock.instant()), actor);
        return Map.of("org_id", orgId, "capability", capability, "max_concurrency", c.intValue(), "daily_limit", d.longValue());
    }
}
