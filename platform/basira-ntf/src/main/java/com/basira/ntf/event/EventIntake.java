package com.basira.ntf.event;

import com.basira.sdk.event.EventEnvelope;
import com.basira.sdk.event.IdempotentConsumer;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 事件入口：解析统一事件结构，在“本服务身份 + 消息头中的组织”的上下文和事务中处理，同一事件只处理一次。
 * 处理失败时抛出异常，事务回滚，由 Kafka 重试，重试耗尽转入死信主题。
 */
@Component
public class EventIntake {

    public static final String CONSUMER = "ntf";
    private static final Logger log = LoggerFactory.getLogger(EventIntake.class);

    private final IdempotentConsumer consumer;
    private final EventRouter router;
    private final ObjectMapper json;

    public EventIntake(IdempotentConsumer consumer, EventRouter router, ObjectMapper json) {
        this.consumer = consumer;
        this.router = router;
        this.json = json;
    }

    /** @return 是否执行了处理（重复的事件、不关心的类型返回 false） */
    public boolean handle(Map<String, String> headers, String payload) {
        EventEnvelope env;
        try {
            env = json.readValue(payload, EventEnvelope.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("Malformed event payload", e);
        }
        if (headers.get("org_id") != null && !headers.get("org_id").equals(env.orgId())) {
            throw new IllegalArgumentException("Event org_id does not match message header: " + env.eventId());
        }
        boolean[] handled = {false};
        consumer.consume(CONSUMER, headers, ctx -> handled[0] = router.route(env));
        if (!handled[0]) {
            log.debug("Ignored event {} of type {}", env.eventId(), env.type());
        }
        return handled[0];
    }
}
