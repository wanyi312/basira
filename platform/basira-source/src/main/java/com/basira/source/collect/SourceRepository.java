package com.basira.source.collect;

import com.basira.source.adapter.SourceContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Array;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

/** 信源配置、调度状态、检查点、调用次数、采集记录（平台级表，不按组织隔离）。 */
@Repository
public class SourceRepository {

    static final String COLUMNS = """
            id, type, adapter, name, mode, config, credential_ref, egress_domains, schedule_seconds, rate_limit_per_min,
            daily_call_limit, default_reliability, status, status_detail, status_changed_at, enabled, next_run_at,
            consecutive_failures, last_success_at, last_item_at, version""";

    public record Run(String sourceId, String worker, Instant startedAt, Instant finishedAt, String outcome, int fetched,
                      int newItems, int duplicates, int rejected, Integer httpStatus, String error) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final RowMapper<SourceRecord> mapper;

    public SourceRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
        this.mapper = (rs, i) -> new SourceRecord(rs.getString("id"), rs.getString("type"), rs.getString("adapter"),
                rs.getString("name"), rs.getString("mode"), tree(rs.getString("config")), rs.getString("credential_ref"),
                strings(rs.getArray("egress_domains")), rs.getInt("schedule_seconds"), integer(rs, "rate_limit_per_min"),
                integer(rs, "daily_call_limit"), rs.getString("default_reliability").charAt(0), rs.getString("status"),
                tree(rs.getString("status_detail")), instant(rs, "status_changed_at"), rs.getBoolean("enabled"),
                instant(rs, "next_run_at"), rs.getInt("consecutive_failures"), instant(rs, "last_success_at"),
                instant(rs, "last_item_at"), rs.getInt("version"));
    }

    public Optional<SourceRecord> find(String id) {
        return jdbc.query("SELECT " + COLUMNS + " FROM src_source WHERE id = ?", mapper, id).stream().findFirst();
    }

    public List<SourceRecord> all() {
        return jdbc.query("SELECT " + COLUMNS + " FROM src_source ORDER BY type, name", mapper);
    }

    public List<SourceRecord> enabled() {
        return jdbc.query("SELECT " + COLUMNS + " FROM src_source WHERE enabled ORDER BY id", mapper);
    }

    /** 一轮采集结束后更新调度状态。 */
    public void afterRun(String id, Instant nextRunAt, int consecutiveFailures, Instant lastSuccessAt, Instant lastItemAt) {
        jdbc.update("""
                UPDATE src_source SET next_run_at = ?, consecutive_failures = ?,
                  last_success_at = COALESCE(?, last_success_at),
                  last_item_at = CASE WHEN ?::timestamptz IS NULL THEN last_item_at
                                      ELSE GREATEST(COALESCE(last_item_at, ?::timestamptz), ?::timestamptz) END
                WHERE id = ?""", ts(nextRunAt), consecutiveFailures, ts(lastSuccessAt), ts(lastItemAt), ts(lastItemAt),
                ts(lastItemAt), id);
    }

    /** 只在状态确实变化时更新。@return 是否变化 */
    public boolean changeStatus(String id, String expected, String status, Map<String, Object> detail, Instant at) {
        return jdbc.update("""
                UPDATE src_source SET status = ?, status_detail = ?::jsonb, status_changed_at = ?
                WHERE id = ? AND status = ?""", status, write(detail), ts(at), id, expected) > 0;
    }

    public void updateDetail(String id, Map<String, Object> detail) {
        jdbc.update("UPDATE src_source SET status_detail = ?::jsonb WHERE id = ?", write(detail), id);
    }

    public void requestRun(String id, Instant at) {
        jdbc.update("UPDATE src_source SET next_run_at = ? WHERE id = ?", ts(at), id);
    }

    public List<SourceContext.Area> areasFor(String sourceId) {
        return jdbc.query("""
                SELECT id, name, center_lat, center_lng, radius_km FROM src_collection_area
                WHERE enabled AND ? = ANY(source_ids) ORDER BY id""",
                (rs, i) -> new SourceContext.Area(rs.getString("id"), rs.getString("name"), rs.getDouble("center_lat"),
                        rs.getDouble("center_lng"), rs.getInt("radius_km")), sourceId);
    }

    // ---------- 检查点 ----------

    public Map<String, Map<String, Object>> checkpoints(String sourceId) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        jdbc.query("SELECT scope, cursor FROM src_checkpoint WHERE source_id = ?", rs -> {
            out.put(rs.getString("scope"), map(rs.getString("cursor")));
        }, sourceId);
        return out;
    }

    public void saveCheckpoints(String sourceId, Map<String, Map<String, Object>> cps, Instant at) {
        cps.forEach((scope, cursor) -> jdbc.update("""
                INSERT INTO src_checkpoint (source_id, scope, cursor, updated_at) VALUES (?, ?, ?::jsonb, ?)
                ON CONFLICT (source_id, scope) DO UPDATE SET cursor = EXCLUDED.cursor, updated_at = EXCLUDED.updated_at""",
                sourceId, scope, write(cursor), ts(at)));
    }

    // ---------- 按次计费 ----------

    public int callsOn(String sourceId, LocalDate day) {
        List<Integer> r = jdbc.queryForList("SELECT calls FROM src_source_usage WHERE source_id = ? AND day = ?",
                Integer.class, sourceId, day);
        return r.isEmpty() ? 0 : r.get(0);
    }

    public void addCalls(String sourceId, LocalDate day, int calls) {
        if (calls > 0) {
            jdbc.update("""
                    INSERT INTO src_source_usage (source_id, day, calls) VALUES (?, ?, ?)
                    ON CONFLICT (source_id, day) DO UPDATE SET calls = src_source_usage.calls + EXCLUDED.calls""",
                    sourceId, day, calls);
        }
    }

    /** @return 今天是否第一次标记（只通知一次） */
    public boolean markLimitNotified(String sourceId, LocalDate day) {
        jdbc.update("INSERT INTO src_source_usage (source_id, day) VALUES (?, ?) ON CONFLICT DO NOTHING", sourceId, day);
        return jdbc.update("UPDATE src_source_usage SET limit_notified = TRUE WHERE source_id = ? AND day = ? AND NOT limit_notified",
                sourceId, day) > 0;
    }

    // ---------- 采集记录 ----------

    public void insertRun(Run r) {
        jdbc.update("""
                INSERT INTO src_fetch_run (source_id, worker, started_at, finished_at, outcome, fetched, new_items, duplicates,
                  rejected, http_status, error) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                r.sourceId(), r.worker(), ts(r.startedAt()), ts(r.finishedAt()), r.outcome(), r.fetched(), r.newItems(),
                r.duplicates(), r.rejected(), r.httpStatus(), r.error() == null ? null : truncate(r.error(), 2000));
    }

    /** 最近 n 次采集的结果（不含 SKIPPED），新的在前。 */
    public List<String> recentOutcomes(String sourceId, int n) {
        return jdbc.queryForList("""
                SELECT outcome FROM src_fetch_run WHERE source_id = ? AND outcome <> 'SKIPPED'
                ORDER BY started_at DESC LIMIT ?""", String.class, sourceId, n);
    }

    public List<Map<String, Object>> runs(String sourceId, int limit) {
        return jdbc.query("""
                SELECT id, worker, started_at, finished_at, outcome, fetched, new_items, duplicates, rejected, http_status, error
                FROM src_fetch_run WHERE source_id = ? ORDER BY started_at DESC LIMIT ?""", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getLong("id"));
            m.put("worker", rs.getString("worker"));
            m.put("started_at", instant(rs, "started_at"));
            m.put("finished_at", instant(rs, "finished_at"));
            m.put("outcome", rs.getString("outcome"));
            m.put("fetched", rs.getInt("fetched"));
            m.put("new_items", rs.getInt("new_items"));
            m.put("duplicates", rs.getInt("duplicates"));
            m.put("rejected", rs.getInt("rejected"));
            m.put("http_status", integer(rs, "http_status"));
            m.put("error", rs.getString("error"));
            return m;
        }, sourceId, Math.max(1, Math.min(limit, 500)));
    }

    // ---------- 工具 ----------

    JsonNode tree(String s) {
        try {
            return s == null ? json.createObjectNode() : json.readTree(s);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    Map<String, Object> map(String s) {
        try {
            return json.readValue(s, Map.class);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    String write(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static List<String> strings(Array a) throws SQLException {
        return a == null ? List.of() : new ArrayList<>(Arrays.asList((String[]) a.getArray()));
    }

    static Integer integer(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    static Instant instant(ResultSet rs, String col) throws SQLException {
        Timestamp t = rs.getTimestamp(col);
        return t == null ? null : t.toInstant();
    }

    static Timestamp ts(Instant i) {
        return i == null ? null : Timestamp.from(i);
    }

    private static String truncate(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }
}
