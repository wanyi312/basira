package com.basira.biz.rule;

import com.basira.biz.alert.AlertRuleService;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 风险分（doc/风险分制设计.md）：素材满足的已发布内容规则的风险权重之和，截到 0–100，按组织保存构成。
 * 与告警的窗口、阈值、抑制无关。分数为 0 时删除记录。
 */
public class RiskScorer {

    /** 规则事实中保存的素材标题、采集时间（重新计算时用）；不是规则字段，规则判断时忽略。 */
    public static final String TITLE = "_title";
    public static final String CAPTURED_AT = "_captured_at";

    private static final Duration RESCORE_WINDOW = Duration.ofDays(7);

    private final AlertRuleService rules;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final int regexBudgetMs;

    public RiskScorer(AlertRuleService rules, JdbcTemplate jdbc, ObjectMapper json, Clock clock, int regexBudgetMs) {
        this.rules = rules;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.regexBudgetMs = regexBudgetMs;
    }

    public static String level(int score) {
        if (score >= 80) {
            return "critical";
        }
        if (score >= 55) {
            return "high";
        }
        if (score >= 30) {
            return "medium";
        }
        return "low";
    }

    /** 有带权重的已发布内容规则的组织（公共素材在这些组织打分）。 */
    public List<String> orgs() {
        return jdbc.queryForList("SELECT org_id FROM biz_risk_orgs()", String.class);
    }

    /** 在当前组织中按已发布的内容规则计算并保存素材的风险分。@return 风险分（0 表示没有） */
    public int score(String assetId, Map<String, Object> facts) {
        return score(assetId, facts, weighted());
    }

    /** 当前组织最近 7 天有规则事实的素材，按现在的规则重新计算。@return 重新计算的素材数 */
    public int rescore() {
        List<AlertRuleService.Rule> weighted = weighted();
        List<String[]> latest = jdbc.query("""
                SELECT DISTINCT ON (subject_key) subject_key, facts::text AS facts FROM biz_rule_fact
                WHERE org_id = current_setting('app.org_id', true) AND rule_type = 'content' AND subject_key LIKE 'asset:%' AND at >= ?
                ORDER BY subject_key, at DESC""", (rs, i) -> new String[] {rs.getString(1), rs.getString(2)},
                Sql.ts(clock.instant().minus(RESCORE_WINDOW)));
        for (String[] r : latest) {
            score(r[0].substring("asset:".length()), FactLog.decode(json, r[1]), weighted);
        }
        // 所有带权重的规则都停用后，剩下的分数（含 7 天以前的）不再有依据
        if (weighted.isEmpty()) {
            jdbc.update("DELETE FROM biz_risk_score WHERE org_id = current_setting('app.org_id', true)");
        }
        return latest.size();
    }

    private List<AlertRuleService.Rule> weighted() {
        return rules.published("content").stream().filter(r -> r.def().riskWeight() > 0).toList();
    }

    private int score(String assetId, Map<String, Object> facts, List<AlertRuleService.Rule> weighted) {
        String key = "asset:" + assetId;
        int total = 0;
        List<Map<String, Object>> parts = new ArrayList<>();
        for (AlertRuleService.Rule r : weighted) {
            if (!r.def().matches(facts, regexBudgetMs)) {
                continue;
            }
            total += r.def().riskWeight();
            List<Boolean> passed = r.def().checks(facts, regexBudgetMs);
            List<Map<String, Object>> conds = new ArrayList<>();
            for (int i = 0; i < r.def().conditions().size(); i++) {
                RuleDef.Condition c = r.def().conditions().get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("field", c.field());
                m.put("op", c.op());
                m.put("value", c.radiusKm() != null ? Map.of("center", c.value(), "radius_km", c.radiusKm()) : c.value());
                m.put("passed", passed.get(i));
                conds.add(m);
            }
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("rule_id", r.id());
            p.put("version", r.version());
            p.put("name", r.def().name());
            p.put("weight", r.def().riskWeight());
            p.put("severity", r.def().severity());
            p.put("match", r.def().matchAll() ? "all" : "any");
            p.put("conditions", conds);
            parts.add(p);
        }
        int score = Math.min(100, total);
        if (score <= 0) {
            jdbc.update("DELETE FROM biz_risk_score WHERE org_id = current_setting('app.org_id', true) AND subject_key = ?", key);
            return 0;
        }
        Object title = facts.get(TITLE);
        Object captured = facts.get(CAPTURED_AT);
        Instant at = captured instanceof String s ? Instant.parse(s) : null;
        jdbc.update("""
                INSERT INTO biz_risk_score (org_id, subject_key, asset_id, title, source_type, captured_at, score, level, rules, evaluated_at)
                VALUES (current_setting('app.org_id', true), ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (org_id, subject_key) DO UPDATE SET title = coalesce(EXCLUDED.title, biz_risk_score.title),
                  source_type = coalesce(EXCLUDED.source_type, biz_risk_score.source_type),
                  captured_at = coalesce(EXCLUDED.captured_at, biz_risk_score.captured_at),
                  score = EXCLUDED.score, level = EXCLUDED.level, rules = EXCLUDED.rules, evaluated_at = EXCLUDED.evaluated_at""",
                key, assetId, title == null ? null : cut(String.valueOf(title), 500),
                facts.get("source_type") == null ? null : String.valueOf(facts.get("source_type")), at == null ? null : Sql.ts(at),
                score, level(score), Sql.jsonb(parts), Sql.ts(clock.instant()));
        return score;
    }

    // ---------------------------------------------------------------- 查询

    /** 一批素材的风险分（当前组织）；没有分数的不返回。 */
    public List<Map<String, Object>> forAssets(List<String> assetIds) {
        if (assetIds.isEmpty()) {
            return List.of();
        }
        return jdbc.query("SELECT * FROM biz_risk_score WHERE org_id = current_setting('app.org_id', true) AND asset_id = ANY(?)",
                (rs, i) -> row(rs), (Object) Sql.array(assetIds));
    }

    /** 风险队列：时间范围内有分数的素材，按分数从高到低。 */
    public List<Map<String, Object>> list(String sourceType, String level, int hours, int limit) {
        List<Object> args = new ArrayList<>();
        StringBuilder sql = new StringBuilder("SELECT * FROM biz_risk_score WHERE org_id = current_setting('app.org_id', true) AND captured_at >= ?");
        args.add(Sql.ts(clock.instant().minus(Duration.ofHours(hours))));
        if (sourceType != null) {
            sql.append(" AND source_type = ?");
            args.add(sourceType);
        }
        if (level != null) {
            List<String> levels = atLeast(level);
            sql.append(" AND level = ANY(?)");
            args.add(Sql.array(levels));
        }
        sql.append(" ORDER BY score DESC, captured_at DESC LIMIT ?");
        args.add(limit);
        return jdbc.query(sql.toString(), (rs, i) -> row(rs), args.toArray());
    }

    /** 风险总览：各级别数量、命中最多的规则。 */
    public Map<String, Object> summary(String sourceType, int hours) {
        Instant since = clock.instant().minus(Duration.ofHours(hours));
        String filter = sourceType == null ? "" : " AND source_type = ?";
        List<Object> args = new ArrayList<>(List.of(Sql.ts(since)));
        if (sourceType != null) {
            args.add(sourceType);
        }
        Map<String, Object> levels = new LinkedHashMap<>();
        for (String l : List.of("critical", "high", "medium", "low")) {
            levels.put(l, 0);
        }
        jdbc.query("SELECT level, count(*) FROM biz_risk_score WHERE org_id = current_setting('app.org_id', true) AND captured_at >= ?"
                + filter + " GROUP BY level", rs -> {
                    levels.put(rs.getString(1), rs.getInt(2));
                }, args.toArray());
        List<Map<String, Object>> top = jdbc.query("SELECT r->>'rule_id' AS rule_id, max(r->>'name') AS name, count(*) AS n"
                + " FROM biz_risk_score s, jsonb_array_elements(s.rules) r"
                + " WHERE s.org_id = current_setting('app.org_id', true) AND s.captured_at >= ?" + filter
                + " GROUP BY 1 ORDER BY n DESC LIMIT 10", (rs, i) -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("rule_id", rs.getString("rule_id"));
                    m.put("name", rs.getString("name"));
                    m.put("count", rs.getInt("n"));
                    return m;
                }, args.toArray());
        Integer watched = jdbc.queryForObject("""
                SELECT count(*) FROM biz_watchlist_item i JOIN biz_watchlist w ON w.id = i.watchlist_id
                WHERE w.status = 'ACTIVE' AND i.kind = 'ENTITY'""", Integer.class);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hours", hours);
        out.put("levels", levels);
        out.put("top_rules", top);
        out.put("watched_entities", watched == null ? 0 : watched);
        out.put("weighted_rules", weighted().size());
        return out;
    }

    static List<String> atLeast(String level) {
        List<String> all = List.of("low", "medium", "high", "critical");
        int i = all.indexOf(level);
        if (i < 0) {
            throw Json.bad("level");
        }
        return all.subList(i, all.size());
    }

    private Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("asset_id", rs.getString("asset_id"));
        m.put("title", rs.getString("title"));
        m.put("source_type", rs.getString("source_type"));
        m.put("captured_at", rs.getTimestamp("captured_at") == null ? null : rs.getTimestamp("captured_at").toInstant().toString());
        m.put("score", rs.getInt("score"));
        m.put("level", rs.getString("level"));
        try {
            m.put("rules", json.readValue(rs.getString("rules"), List.class));
        } catch (Exception e) {
            m.put("rules", List.of());
        }
        m.put("evaluated_at", rs.getTimestamp("evaluated_at").toInstant().toString());
        return m;
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
