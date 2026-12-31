package com.basira.source.track;

import com.basira.sdk.context.MessageHeaders;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventEnvelope;
import com.basira.sdk.context.Orgs;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.springframework.kafka.core.KafkaTemplate;

/**
 * 航迹点量大、单点价值低，不经 outbox，直接发送（至少一次；实例故障时缓冲中未发出的点丢失，下一轮采集会再取到当前位置）。
 * 消息使用统一事件结构，消费方可以用 SDK 的幂等消费。
 */
public class KafkaTrackSink implements TrackSink {

    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper json;
    private final Clock clock;
    private final String producer;

    public KafkaTrackSink(KafkaTemplate<String, String> kafka, ObjectMapper json, Clock clock, String producer) {
        this.kafka = kafka;
        this.json = json;
        this.clock = clock;
        this.producer = producer;
    }

    @Override
    public void send(String trackKey, String trackKind, List<Map<String, Object>> batch) {
        String eventId = Ids.ulid();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("track_key", trackKey);
        data.put("track_kind", trackKind);
        data.put("points", batch);
        EventEnvelope env = new EventEnvelope(eventId, TOPIC, 1, clock.instant(), producer, null, Orgs.PUBLIC,
                new EventEnvelope.Actor("SERVICE", "svc:" + producer), null, data);
        try {
            ProducerRecord<String, String> r = new ProducerRecord<>(TOPIC, trackKey, json.writeValueAsString(env));
            r.headers().add(MessageHeaders.EVENT_ID, eventId.getBytes(StandardCharsets.UTF_8));
            r.headers().add(MessageHeaders.ORG_ID, Orgs.PUBLIC.getBytes(StandardCharsets.UTF_8));
            r.headers().add(MessageHeaders.ACTOR_TYPE, "SERVICE".getBytes(StandardCharsets.UTF_8));
            r.headers().add(MessageHeaders.ACTOR_ID, ("svc:" + producer).getBytes(StandardCharsets.UTF_8));
            kafka.send(r);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot send track batch", e);
        }
    }
}
