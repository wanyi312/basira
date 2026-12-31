package com.basira.sdk.event;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.MessageHeaders;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 幂等消费：在同一个事务中先登记事件 ID、再执行处理逻辑。登记冲突说明已处理过，直接跳过。
 * 处理逻辑抛异常时事务回滚、登记也回滚，消息会被重新投递，重试耗尽后由消息框架转入死信队列。
 * 处理逻辑在“消费服务身份 + 消息头中的组织”的上下文中执行。
 */
public class IdempotentConsumer {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final String serviceName;
    private final Set<String> servicePermissions;
    private final Clock clock;

    public IdempotentConsumer(JdbcTemplate jdbc, TransactionTemplate tx, String serviceName,
                              Set<String> servicePermissions, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.serviceName = serviceName;
        this.servicePermissions = Set.copyOf(servicePermissions);
        this.clock = clock;
    }

    /**
     * @param consumer 消费者名称（同一事件可以被同一服务的多个消费者分别处理）
     * @return true 表示本次执行了处理逻辑，false 表示重复消息被跳过
     */
    public boolean consume(String consumer, Map<String, String> headers, Consumer<BasiraContext> handler) {
        String eventId = headers.get(MessageHeaders.EVENT_ID);
        if (eventId == null) {
            throw new IllegalArgumentException("Message without event_id header");
        }
        BasiraContext ctx = MessageHeaders.toConsumerContext(headers, serviceName, servicePermissions);
        return ContextHolder.callWith(ctx, () -> Boolean.TRUE.equals(tx.execute(status -> {
            int inserted = jdbc.update("""
                    INSERT INTO sdk_consumed_event (event_id, consumer, consumed_at) VALUES (?, ?, ?)
                    ON CONFLICT DO NOTHING""", eventId, consumer, Timestamp.from(clock.instant()));
            if (inserted == 0) {
                return false;
            }
            handler.accept(ctx);
            return true;
        })));
    }
}
