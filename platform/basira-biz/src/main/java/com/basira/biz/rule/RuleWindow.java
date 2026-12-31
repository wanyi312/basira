package com.basira.biz.rule;

import com.basira.sdk.context.ContextHolder;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 规则的“窗口计数 → 阈值”（评审 Z54，业务设计 4.2、15.6）：同一规则、同一主体在 {@code window_minutes} 分钟的滑动窗口内
 * 命中次数达到 {@code threshold} 时触发；触发之后窗口内的命中照常触发，由告警的抑制时间合并。
 * 线上（内容、印证、图谱模式、航迹规则）和试运行用同一段计算（{@link #add}）。
 */
public class RuleWindow {

    private final JdbcTemplate jdbc;
    private final Clock clock;

    public RuleWindow(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * 加入一次命中：去掉窗口之外的（早于最新命中减窗口长度），最多保留 {@code threshold} 个。
     * @return 加入后窗口内的命中数是否达到阈值
     */
    public static boolean add(Deque<Instant> hits, Instant at, Duration window, int threshold) {
        if (threshold <= 1) {
            return true;
        }
        // 按时间有序插入（线上的事件可能乱序到达）
        List<Instant> tail = new ArrayList<>();
        while (!hits.isEmpty() && hits.peekLast().isAfter(at)) {
            tail.add(0, hits.pollLast());
        }
        hits.addLast(at);
        hits.addAll(tail);
        Instant newest = hits.peekLast();
        while (!hits.isEmpty() && hits.peekFirst().isBefore(newest.minus(window))) {
            hits.pollFirst();
        }
        while (hits.size() > threshold) {
            hits.pollFirst();
        }
        return hits.size() >= threshold && !at.isBefore(newest.minus(window));
    }

    /**
     * 线上：在当前组织、当前事务中加入本次的命中时间（一批航迹点可以有多个）。
     * @return 是否有一次命中使窗口内达到阈值
     */
    public boolean hit(RuleDef def, String ruleId, String subjectKey, Collection<Instant> ats) {
        if (def.threshold() <= 1) {
            return !ats.isEmpty();
        }
        String org = ContextHolder.require().orgId();
        String key = subjectKey.length() > 120 ? subjectKey.substring(0, 120) : subjectKey;
        jdbc.update("""
                INSERT INTO biz_rule_window (org_id, rule_id, subject_key, hits, updated_at) VALUES (?, ?, ?, '{}', ?)
                ON CONFLICT DO NOTHING""", org, ruleId, key, Timestamp.from(clock.instant()));
        Deque<Instant> hits = jdbc.queryForObject(
                "SELECT hits FROM biz_rule_window WHERE org_id = ? AND rule_id = ? AND subject_key = ? FOR UPDATE",
                (rs, i) -> read(rs.getArray("hits")), org, ruleId, key);
        Duration w = Duration.ofMinutes(def.windowMinutes());
        boolean fired = false;
        for (Instant at : ats.stream().sorted().toList()) {
            fired |= add(hits, at, w, def.threshold());
        }
        jdbc.update("UPDATE biz_rule_window SET hits = ?::timestamptz[], updated_at = ? WHERE org_id = ? AND rule_id = ? AND subject_key = ?",
                hits.stream().map(Instant::toString).toArray(String[]::new), Timestamp.from(clock.instant()), org, ruleId, key);
        return fired;
    }

    private static Deque<Instant> read(Array a) throws java.sql.SQLException {
        Deque<Instant> out = new ArrayDeque<>();
        if (a != null) {
            for (Object o : (Object[]) a.getArray()) {
                out.addLast(((Timestamp) o).toInstant());
            }
        }
        return out;
    }
}
