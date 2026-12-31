package com.basira.biz.rule;

import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 规则试运行（4.2）：用候选规则重放最近 1–7 天记录的事实（本组织和公共），按与正式执行相同的方式计算：
 * 同一主体在窗口内命中次数达到阈值时触发；距上次触发不超过抑制时间的合并到原告警，否则算一条新告警。
 * 不写入任何告警。航迹事实量大：先按规则条件在数据库中预筛选（{@link FactFilter}），超过上限时只算最近的
 * {@value #MAX_FACTS} 条，返回实际覆盖的起始时间 {@code covered_from}。
 */
public class RuleDryRun {

    static final int MAX_FACTS = 200_000;
    static final int SAMPLES = 20;

    private final JdbcTemplate jdbc;
    private final FactLog facts;
    private final ObjectMapper json;
    private final Clock clock;
    private final int regexTimeoutMs;

    public RuleDryRun(JdbcTemplate jdbc, FactLog facts, ObjectMapper json, Clock clock, int regexTimeoutMs) {
        this.jdbc = jdbc;
        this.facts = facts;
        this.json = json;
        this.clock = clock;
        this.regexTimeoutMs = regexTimeoutMs;
    }

    /** {@code POST /alert-rules:dry-run}：请求体与创建规则相同，另加 {@code days}（1–7，默认 7）。 */
    @Transactional(readOnly = true)
    public Map<String, Object> run(Map<String, Object> body) {
        String type = Json.text(body, "type", 24, true);
        RuleDef def = RuleDef.parse(type, body);
        Integer d = Json.integer(body, "days", 1, 7, false);
        int days = d == null ? 7 : d;
        Instant now = clock.instant();
        Instant from = now.minus(Duration.ofDays(days));
        String factType = facts.sampled(type) ? "track" : type;

        Map<String, ArrayDeque<Instant>> windows = new HashMap<>();
        Map<String, Instant> lastFire = new HashMap<>();
        Duration window = Duration.ofMinutes(def.windowMinutes());
        Duration suppression = Duration.ofMinutes(def.suppressionMinutes());
        long[] counters = new long[4]; // 扫描、满足条件、新告警、合并
        Map<LocalDate, Integer> perDay = new TreeMap<>();
        Map<String, Boolean> subjects = new HashMap<>();
        List<Map<String, Object>> samples = new ArrayList<>();
        FactFilter filter = factType.equals("track") ? FactFilter.of(def) : FactFilter.of(null);
        List<Object> args = new ArrayList<>();
        args.add(factType);
        args.add(Sql.ts(from));
        args.addAll(filter.args);
        args.add(MAX_FACTS + 1);
        // 取最近的 MAX_FACTS + 1 条再按时间正序重放；多取的一条（最早的）只用来判断是否超出上限
        boolean[] over = {false};
        Instant[] coveredFrom = {null};
        jdbc.query("SELECT subject_key, facts, at, count(*) OVER () AS n FROM ("
                        + "SELECT id, subject_key, facts::text AS facts, at FROM biz_rule_fact WHERE rule_type = ? AND at >= ?" + filter.sql
                        + " ORDER BY at DESC, id DESC LIMIT ?) t ORDER BY at, id",
                rs -> {
                    if (coveredFrom[0] == null && !over[0] && rs.getLong("n") > MAX_FACTS) {
                        over[0] = true;
                        return;
                    }
                    if (coveredFrom[0] == null) {
                        coveredFrom[0] = rs.getTimestamp("at").toInstant();
                    }
                    counters[0]++;
                    Map<String, Object> f = FactLog.decode(json, rs.getString("facts"));
                    if (!def.matches(f, regexTimeoutMs)) {
                        return;
                    }
                    counters[1]++;
                    String subject = rs.getString("subject_key");
                    Instant at = rs.getTimestamp("at").toInstant();
                    // 与线上相同的滑动窗口计数（评审 Z54）
                    if (!RuleWindow.add(windows.computeIfAbsent(subject, k -> new ArrayDeque<>()), at, window, def.threshold())) {
                        return;
                    }
                    Instant prev = lastFire.get(subject);
                    lastFire.put(subject, at);
                    if (prev != null && !suppression.isZero() && !prev.isBefore(at.minus(suppression))) {
                        counters[3]++;
                        return;
                    }
                    counters[2]++;
                    subjects.put(subject, true);
                    perDay.merge(LocalDate.ofInstant(at, ZoneOffset.UTC), 1, Integer::sum);
                    if (samples.size() < SAMPLES) {
                        samples.add(Map.of("subject_key", subject, "at", at.toString()));
                    }
                }, args.toArray());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("days", days);
        out.put("from", from.toString());
        out.put("facts_scanned", counters[0]);
        out.put("truncated", over[0]);
        if (over[0] && coveredFrom[0] != null) {
            out.put("covered_from", coveredFrom[0].toString());
        }
        out.put("matched", counters[1]);
        out.put("alerts", counters[2]);
        out.put("merged_hits", counters[3]);
        out.put("subjects", subjects.size());
        out.put("per_day", perDay.entrySet().stream().map(e -> Map.of("date", e.getKey().toString(), "alerts", e.getValue())).toList());
        out.put("samples", samples);
        out.put("sampled", facts.sampled(type));
        if (facts.sampled(type)) {
            out.put("sample_minutes", facts.sampleMinutes());
            out.put("unarchived_sample_minutes", facts.unarchivedSampleMinutes());
        }
        return out;
    }
}
