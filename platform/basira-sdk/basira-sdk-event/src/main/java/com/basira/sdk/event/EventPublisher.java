package com.basira.sdk.event;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.MessageHeaders;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 发布事件：写入 outbox 表，与业务数据在同一个本地事务中。业务回滚时事件也不会发出。
 * 必须在事务中调用（{@code MANDATORY}），防止在事务外写 outbox 导致“事件发了、业务没提交”。
 */
public class EventPublisher {

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final String producer;
    private final Clock clock;

    public EventPublisher(JdbcTemplate jdbc, ObjectMapper json, String producer, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.producer = producer;
        this.clock = clock;
    }

    /**
     * @param topic   主题
     * @param key     分区键（同一对象的事件用同一个键，落在同一分区）。平台不保证事件顺序，消费者不得依赖先后（SDK 设计 2.6“事件顺序”），可为空
     * @param type    事件类型
     * @param data    事件数据
     * @return 事件 ID
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public String publish(String topic, String key, String type, Map<String, Object> data) {
        BasiraContext ctx = ContextHolder.require();
        String eventId = Ids.ulid();
        Instant now = clock.instant();
        EventEnvelope env = new EventEnvelope(eventId, type, 1, now, producer, ctx.traceId(), ctx.orgId(),
                new EventEnvelope.Actor(ctx.actorType().name(), ctx.actorId()),
                ctx.delegation() == null ? null : ctx.delegation().grantId(), data);
        try {
            jdbc.update("""
                    INSERT INTO sdk_outbox (event_id, topic, msg_key, headers, payload, status, next_attempt_at, created_at)
                    VALUES (?, ?, ?, ?::jsonb, ?::jsonb, 'PENDING', ?, ?)""",
                    eventId, topic, key, json.writeValueAsString(MessageHeaders.fromContext(ctx, eventId)),
                    json.writeValueAsString(env), Timestamp.from(now), Timestamp.from(now));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("Event data is not serializable", e);
        }
        return eventId;
    }
}
