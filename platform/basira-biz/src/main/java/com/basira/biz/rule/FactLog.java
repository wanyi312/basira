package com.basira.biz.rule;

import com.basira.biz.support.OrgScope;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.Orgs;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 规则事实日志（试运行用，4.2）。记录失败不影响规则执行。
 * <ul>
 *   <li>内容、印证、图谱模式：每次执行记录一条（当前组织）；长文本截断到 20000 字。</li>
 *   <li>航迹：数据量大，每条航迹每 {@code sampleMinutes} 分钟记录一个点（PUBLIC），试运行结果是估计值；
 *       只供规则判断、不保存的点（态势全球航迹）每 {@code unarchivedSampleMinutes} 分钟一个。</li>
 * </ul>
 */
public class FactLog {

    private static final Logger log = LoggerFactory.getLogger(FactLog.class);
    static final int MAX_TEXT = 20_000;
    public static final Duration RETENTION = Duration.ofDays(7);

    private final JdbcTemplate jdbc;
    private final OrgScope orgScope;
    private final ObjectMapper json;
    private final Clock clock;
    private final long sampleMinutes;
    private final long unarchivedSampleMinutes;
    /** 每条航迹上次记录的时间。 */
    private final Map<String, Instant> lastTrackRecord = new ConcurrentHashMap<>();

    public FactLog(JdbcTemplate jdbc, OrgScope orgScope, ObjectMapper json, Clock clock, long sampleMinutes) {
        this(jdbc, orgScope, json, clock, sampleMinutes, sampleMinutes);
    }

    public FactLog(JdbcTemplate jdbc, OrgScope orgScope, ObjectMapper json, Clock clock, long sampleMinutes, long unarchivedSampleMinutes) {
        this.jdbc = jdbc;
        this.orgScope = orgScope;
        this.json = json;
        this.clock = clock;
        this.sampleMinutes = Math.max(1, sampleMinutes);
        this.unarchivedSampleMinutes = Math.max(this.sampleMinutes, unarchivedSampleMinutes);
    }

    /** 在当前组织中记录。 */
    public void record(String type, String subjectKey, Map<String, Object> facts, Instant at) {
        try {
            jdbc.update("INSERT INTO biz_rule_fact (org_id, rule_type, subject_key, facts, at) VALUES (current_setting('app.org_id', true), ?, ?, ?::jsonb, ?)",
                    type, cut(subjectKey, 80), json.writeValueAsString(encode(facts)), Sql.ts(at == null ? clock.instant() : at));
        } catch (Exception e) {
            log.debug("Rule fact not recorded: {}", e.toString());
        }
    }

    /** 航迹事实（公共），按航迹抽样：距该航迹上次记录不足抽样间隔的点不记录。 */
    public void track(String trackKey, Map<String, Object> facts, Instant at) {
        track(trackKey, facts, at, true);
    }

    /** @param archived false 为只供规则判断、不保存的点，按 {@code unarchivedSampleMinutes} 抽样 */
    public void track(String trackKey, Map<String, Object> facts, Instant at, boolean archived) {
        Duration every = Duration.ofMinutes(archived ? sampleMinutes : unarchivedSampleMinutes);
        Instant prev = lastTrackRecord.get(trackKey);
        if (prev != null && at.isBefore(prev.plus(every)) && !at.isBefore(prev)) {
            return;
        }
        if (lastTrackRecord.size() > 200_000) {
            lastTrackRecord.clear();
        }
        lastTrackRecord.put(trackKey, at);
        Map<String, Object> f = new LinkedHashMap<>(facts);
        orgScope.run(Orgs.PUBLIC, () -> {
            record("track", "track:" + trackKey, f, at);
        });
    }

    public boolean sampled(String type) {
        return "geofence".equals(type) || "track_anomaly".equals(type);
    }

    public long sampleMinutes() {
        return sampleMinutes;
    }

    public long unarchivedSampleMinutes() {
        return unarchivedSampleMinutes;
    }

    public int purge() {
        Integer n = orgScope.call(Orgs.PLATFORM, () -> jdbc.queryForObject("SELECT biz_rule_fact_purge(?)", Integer.class,
                Sql.ts(clock.instant().minus(RETENTION))));
        return n == null ? 0 : n;
    }

    /** 事实 → JSON：集合转为数组，位置转为 [lat, lng]，长文本截断。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> encode(Map<String, Object> facts) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (var e : facts.entrySet()) {
            Object v = e.getValue();
            if ("position".equals(e.getKey()) && v instanceof List<?> l) {
                List<double[]> pts = (List<double[]>) l;
                out.put("position", pts.stream().map(p -> List.of(p[0], p[1])).toList());
            } else if (v instanceof Collection<?> c) {
                out.put(e.getKey(), new ArrayList<>(c));
            } else if (v instanceof String s) {
                out.put(e.getKey(), cut(s, MAX_TEXT));
            } else {
                out.put(e.getKey(), v);
            }
        }
        return out;
    }

    /** JSON → 事实（{@link RuleDef#matches} 的格式）。 */
    static Map<String, Object> decode(ObjectMapper json, String text) {
        try {
            Map<String, Object> m = json.readValue(text, new TypeReference<Map<String, Object>>() { });
            if (m.get("position") instanceof List<?> l) {
                List<double[]> pts = new ArrayList<>();
                for (Object o : l) {
                    if (o instanceof List<?> p && p.size() == 2) {
                        pts.add(new double[] {((Number) p.get(0)).doubleValue(), ((Number) p.get(1)).doubleValue()});
                    }
                }
                m.put("position", pts);
            }
            return m;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}
