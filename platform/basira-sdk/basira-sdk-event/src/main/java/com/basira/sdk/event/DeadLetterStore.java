package com.basira.sdk.event;

import com.basira.sdk.context.MessageHeaders;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 死信表 {@code sdk_dead_letter}：收集、列表、重放、丢弃。
 * 重放先把状态从 NEW 改为 REPLAYING（同一条只能有一个人在重放），处理成功记为 REPLAYED，失败退回 NEW 并记下错误。
 */
public class DeadLetterStore {

    /** 收集到的一条死信。 */
    public record Incoming(String dltTopic, int dltPartition, long dltOffset, String originalTopic, Integer originalPartition,
                           Long originalOffset, String consumerGroup, String key, Map<String, String> headers, String payload,
                           String exceptionClass, String exceptionMessage, String stacktrace, Instant failedAt) {
    }

    /** 重放结果。 */
    public record ReplayResult(boolean ok, String error) {
    }

    static final int MAX_TEXT = 16_000;
    private static final String COLUMNS = """
            id, original_topic, original_partition, original_offset, consumer_group, msg_key, headers::text AS headers,
            exception_class, exception_message, failed_at, status, replay_attempts, last_replay_error, handled_by, handled_at, note""";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public DeadLetterStore(JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** 记录一条死信；同一条（死信主题、分区、位移）重复收到时忽略。返回是否新增。 */
    public boolean record(Incoming in) {
        return jdbc.update("""
                INSERT INTO sdk_dead_letter (dlt_topic, dlt_partition, dlt_offset, original_topic, original_partition, original_offset,
                  consumer_group, msg_key, headers, payload, exception_class, exception_message, stacktrace, failed_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?)
                ON CONFLICT (dlt_topic, dlt_partition, dlt_offset) DO NOTHING""",
                in.dltTopic(), in.dltPartition(), in.dltOffset(), in.originalTopic(), in.originalPartition(), in.originalOffset(),
                in.consumerGroup(), cut(in.key(), 256), write(in.headers()), in.payload(), cut(in.exceptionClass(), 256),
                cut(in.exceptionMessage(), MAX_TEXT), cut(in.stacktrace(), MAX_TEXT), Timestamp.from(in.failedAt())) == 1;
    }

    /** 列表（不含消息内容和堆栈），按时间倒序；status 为空表示全部。 */
    public List<Map<String, Object>> list(String status, int limit) {
        int n = Math.max(1, Math.min(limit, 500));
        return status == null || status.isBlank()
                ? jdbc.query("SELECT " + COLUMNS + " FROM sdk_dead_letter ORDER BY id DESC LIMIT ?", this::summary, n)
                : jdbc.query("SELECT " + COLUMNS + " FROM sdk_dead_letter WHERE status = ? ORDER BY id DESC LIMIT ?", this::summary, status, n);
    }

    /** 各状态的条数。 */
    public Map<String, Integer> counts() {
        Map<String, Integer> m = new LinkedHashMap<>();
        for (String s : List.of("NEW", "REPLAYING", "REPLAYED", "DISCARDED")) {
            m.put(s, 0);
        }
        jdbc.query("SELECT status, count(*) AS n FROM sdk_dead_letter GROUP BY status", rs -> {
            m.put(rs.getString("status"), rs.getInt("n"));
        });
        return m;
    }

    /** 完整内容：在列表字段之外加上消息内容和堆栈。 */
    public Optional<Map<String, Object>> get(long id) {
        return jdbc.query("SELECT " + COLUMNS + ", payload, stacktrace FROM sdk_dead_letter WHERE id = ?", (rs, i) -> {
            Map<String, Object> m = summary(rs, i);
            m.put("payload", rs.getString("payload"));
            m.put("stacktrace", rs.getString("stacktrace"));
            return m;
        }, id).stream().findFirst();
    }

    /**
     * 重放：只有 NEW 状态可以重放。
     *
     * @return empty 表示不存在或状态不允许
     */
    public Optional<ReplayResult> replay(long id, String actor, DeadLetterReplayer replayer) {
        Timestamp now = Timestamp.from(clock.instant());
        List<Map<String, Object>> claimed = jdbc.queryForList("""
                UPDATE sdk_dead_letter SET status = 'REPLAYING', replay_attempts = replay_attempts + 1, handled_by = ?, handled_at = ?
                WHERE id = ? AND status = 'NEW' RETURNING original_topic, headers::text AS headers, payload""", actor, now, id);
        if (claimed.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> row = claimed.get(0);
        try {
            replayer.replay((String) row.get("original_topic"), read((String) row.get("headers")), (String) row.get("payload"));
        } catch (RuntimeException e) {
            String error = cut(e.getClass().getName() + ": " + e.getMessage(), MAX_TEXT);
            jdbc.update("UPDATE sdk_dead_letter SET status = 'NEW', last_replay_error = ?, handled_by = ?, handled_at = ? WHERE id = ?",
                    error, actor, now, id);
            return Optional.of(new ReplayResult(false, error));
        }
        jdbc.update("UPDATE sdk_dead_letter SET status = 'REPLAYED', last_replay_error = NULL, handled_by = ?, handled_at = ? WHERE id = ?",
                actor, now, id);
        return Optional.of(new ReplayResult(true, null));
    }

    /** 丢弃：只有 NEW 状态可以丢弃，必须写明原因。返回是否成功。 */
    public boolean discard(long id, String actor, String note) {
        return jdbc.update("""
                UPDATE sdk_dead_letter SET status = 'DISCARDED', note = ?, handled_by = ?, handled_at = ?
                WHERE id = ? AND status = 'NEW'""", cut(note, 2000), actor, Timestamp.from(clock.instant()), id) == 1;
    }

    /** 处理过的死信保留一段时间后删除；NEW 的一直保留。 */
    public int purgeHandled(java.time.Duration retention) {
        return jdbc.update("DELETE FROM sdk_dead_letter WHERE status IN ('REPLAYED', 'DISCARDED') AND handled_at < ?",
                Timestamp.from(clock.instant().minus(retention)));
    }

    /** 进程在重放中途退出时，REPLAYING 会一直留着：超过一段时间的退回 NEW。 */
    public int releaseStuck(java.time.Duration after) {
        return jdbc.update("UPDATE sdk_dead_letter SET status = 'NEW', last_replay_error = 'interrupted' "
                + "WHERE status = 'REPLAYING' AND handled_at < ?", Timestamp.from(clock.instant().minus(after)));
    }

    private Map<String, Object> summary(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getLong("id"));
        m.put("original_topic", rs.getString("original_topic"));
        m.put("original_partition", rs.getObject("original_partition"));
        m.put("original_offset", rs.getObject("original_offset"));
        m.put("consumer_group", rs.getString("consumer_group"));
        m.put("msg_key", rs.getString("msg_key"));
        Map<String, String> h = read(rs.getString("headers"));
        m.put("event_id", h.get(MessageHeaders.EVENT_ID));
        m.put("trace_id", h.get(MessageHeaders.TRACE_ID));
        m.put("org_id", h.get(MessageHeaders.ORG_ID));
        m.put("headers", h);
        m.put("exception_class", rs.getString("exception_class"));
        m.put("exception_message", rs.getString("exception_message"));
        m.put("failed_at", iso(rs.getTimestamp("failed_at")));
        m.put("status", rs.getString("status"));
        m.put("replay_attempts", rs.getInt("replay_attempts"));
        m.put("last_replay_error", rs.getString("last_replay_error"));
        m.put("handled_by", rs.getString("handled_by"));
        m.put("handled_at", iso(rs.getTimestamp("handled_at")));
        m.put("note", rs.getString("note"));
        return m;
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }

    private String write(Map<String, String> m) {
        try {
            return json.writeValueAsString(m == null ? Map.of() : m);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private Map<String, String> read(String s) {
        try {
            return s == null ? Map.of() : json.readValue(s, new TypeReference<LinkedHashMap<String, String>>() { });
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    static String cut(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }
}
