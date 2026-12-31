package com.basira.sdk.event;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 后台投递 outbox：取到期的 PENDING 记录（{@code FOR UPDATE SKIP LOCKED}，多实例并行不重复），逐条发送。
 * 失败按指数退避（2^n 秒，最长 10 分钟），一直重试、不放弃（评审 Z58：审计事件也走 outbox，放弃即丢失）；
 * 达到 {@code maxAttempts} 次时记一条错误日志，之后由指标 basira_outbox_oldest_pending_seconds 告警。
 * 只有消息本身有问题（无法解析、超过 Kafka 的大小上限）时标记为 FAILED，可在 /admin/outbox 查看、修复后重发。
 * 语义为“至少一次”，消费方必须幂等。
 */
public class OutboxRelay {

    private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OutboxSender sender;
    private final ObjectMapper json;
    private final Clock clock;
    private final int batchSize;
    private final int maxAttempts;
    /** 本实例上次发送失败后还没有成功发送过（重启后为 true：可能有上一次运行留下的退避中的事件）。 */
    private volatile boolean failedBefore = true;

    public OutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, OutboxSender sender, ObjectMapper json, Clock clock,
                       int batchSize, int maxAttempts) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.sender = sender;
        this.json = json;
        this.clock = clock;
        this.batchSize = batchSize;
        this.maxAttempts = maxAttempts;
    }

    /** 处理一批，返回成功发送的条数。由定时任务反复调用。 */
    public int relayOnce() {
        Integer sent = tx.execute(status -> {
            Instant now = clock.instant();
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT id, topic, msg_key, headers::text AS headers, payload::text AS payload, attempts
                    FROM sdk_outbox WHERE status = 'PENDING' AND next_attempt_at <= ?
                    ORDER BY id LIMIT ? FOR UPDATE SKIP LOCKED""", Timestamp.from(now), batchSize);
            int ok = 0;
            for (Map<String, Object> r : rows) {
                long id = ((Number) r.get("id")).longValue();
                int attempts = ((Number) r.get("attempts")).intValue() + 1;
                try {
                    Map<String, String> headers = json.readValue((String) r.get("headers"), new TypeReference<>() { });
                    sender.send((String) r.get("topic"), (String) r.get("msg_key"), headers, (String) r.get("payload"));
                    jdbc.update("UPDATE sdk_outbox SET status='SENT', attempts=?, sent_at=? WHERE id=?",
                            attempts, Timestamp.from(now), id);
                    ok++;
                } catch (Exception e) {
                    failedBefore = true;
                    boolean poison = isPoison(e);
                    long delay = Math.min(Duration.ofMinutes(10).toSeconds(), 1L << Math.min(attempts, 20));
                    jdbc.update("UPDATE sdk_outbox SET status=?, attempts=?, last_error=?, next_attempt_at=? WHERE id=?",
                            poison ? "FAILED" : "PENDING", attempts, String.valueOf(e.getMessage()),
                            Timestamp.from(now.plusSeconds(delay)), id);
                    if (poison) {
                        log.error("Outbox event {} cannot be sent (message rejected), marked FAILED", id, e);
                    } else if (attempts == maxAttempts) {
                        log.error("Outbox event {} still not sent after {} attempts, will keep retrying", id, attempts, e);
                    }
                }
            }
            // 发送恢复（第 3 批实测第 24 项）：之前失败、正在退避的事件（最长 10 分钟）立即可发，下一轮按 id 顺序发出。
            // 否则恢复后新事件先发、旧事件还在等，审计看到序号断档并发出“审计断档”严重告警，各服务的积压也要多等几分钟
            if (ok > 0 && failedBefore) {
                int n = jdbc.update("UPDATE sdk_outbox SET next_attempt_at = ? WHERE status = 'PENDING' AND next_attempt_at > ?",
                        Timestamp.from(now), Timestamp.from(now));
                failedBefore = false;
                if (n > 0) {
                    log.info("Outbox sending recovered, {} waiting event(s) rescheduled now", n);
                }
            }
            return ok;
        });
        return sent == null ? 0 : sent;
    }

    /** 消息本身的问题（重试也不会成功）：无法解析、超过大小上限、序列化失败。 */
    static boolean isPoison(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String n = t.getClass().getSimpleName();
            if (t instanceof com.fasterxml.jackson.core.JsonProcessingException || n.equals("RecordTooLargeException")
                    || n.equals("SerializationException") || n.equals("InvalidRecordException")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    /** 各状态的条数和最早一条未发送记录的等待秒数（用于指标）。 */
    public Map<String, Long> stats() {
        Map<String, Long> m = new java.util.LinkedHashMap<>();
        m.put("PENDING", 0L);
        m.put("FAILED", 0L);
        m.put("oldest_pending_seconds", 0L);
        jdbc.query("SELECT status, count(*) AS n FROM sdk_outbox WHERE status <> 'SENT' GROUP BY status",
                rs -> { m.put(rs.getString("status"), rs.getLong("n")); });
        Timestamp oldest = jdbc.queryForObject("SELECT min(created_at) FROM sdk_outbox WHERE status = 'PENDING'", Timestamp.class);
        if (oldest != null) {
            m.put("oldest_pending_seconds", Math.max(0, Duration.between(oldest.toInstant(), clock.instant()).toSeconds()));
        }
        return m;
    }

    /** 未发送的记录（FAILED 在前），供运维查看。 */
    public List<Map<String, Object>> unsent(int limit) {
        return jdbc.queryForList("""
                SELECT id, event_id, topic, msg_key, status, attempts, last_error, created_at, next_attempt_at
                FROM sdk_outbox WHERE status <> 'SENT' ORDER BY (status = 'FAILED') DESC, id LIMIT ?""", Math.min(limit, 500));
    }

    /** 把 FAILED 记录（{@code id} 为空时全部）退回 PENDING，立即重发。返回条数。 */
    public int retryFailed(Long id) {
        return id == null
                ? jdbc.update("UPDATE sdk_outbox SET status='PENDING', next_attempt_at=? WHERE status='FAILED'", Timestamp.from(clock.instant()))
                : jdbc.update("UPDATE sdk_outbox SET status='PENDING', next_attempt_at=? WHERE status='FAILED' AND id=?",
                        Timestamp.from(clock.instant()), id);
    }

    /** 清理已发送超过保留期（默认 7 天）的记录。 */
    public int purgeSent(Duration retention) {
        return jdbc.update("DELETE FROM sdk_outbox WHERE status='SENT' AND sent_at < ?",
                Timestamp.from(clock.instant().minus(retention)));
    }
}
