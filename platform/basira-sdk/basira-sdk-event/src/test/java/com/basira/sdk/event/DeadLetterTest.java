package com.basira.sdk.event;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.support.KafkaHeaders;

class DeadLetterTest {

    static final String DB = TestPostgres.createDatabase("sdkdlt");

    static {
        try (var in = DeadLetterTest.class.getResourceAsStream("/basira/sdk-schema.sql")) {
            TestPostgres.execAsAdmin(DB, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    final JdbcTemplate jdbc = new JdbcTemplate(TestPostgres.adminDataSource(DB));
    final DeadLetterStore store = new DeadLetterStore(jdbc, new ObjectMapper(), Clock.systemUTC());

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE sdk_dead_letter");
    }

    static ConsumerRecord<String, String> dlt(String group, long offset) {
        RecordHeaders h = new RecordHeaders();
        h.add("event_id", "EV-1".getBytes(StandardCharsets.UTF_8));
        h.add("org_id", "ORG-A".getBytes(StandardCharsets.UTF_8));
        h.add(KafkaHeaders.DLT_ORIGINAL_TOPIC, "data.events".getBytes(StandardCharsets.UTF_8));
        h.add(KafkaHeaders.DLT_ORIGINAL_PARTITION, ByteBuffer.allocate(4).putInt(2).array());
        h.add(KafkaHeaders.DLT_ORIGINAL_OFFSET, ByteBuffer.allocate(8).putLong(41L).array());
        if (group != null) {
            h.add(KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP, group.getBytes(StandardCharsets.UTF_8));
        }
        h.add(KafkaHeaders.DLT_EXCEPTION_FQCN, "org.springframework.kafka.listener.ListenerExecutionFailedException".getBytes(StandardCharsets.UTF_8));
        h.add(KafkaHeaders.DLT_EXCEPTION_CAUSE_FQCN, "java.lang.IllegalStateException".getBytes(StandardCharsets.UTF_8));
        h.add(KafkaHeaders.DLT_EXCEPTION_MESSAGE, "boom".getBytes(StandardCharsets.UTF_8));
        return new ConsumerRecord<>("data.events-dlt", 2, offset, 1_765_000_000_000L, TimestampType.CREATE_TIME, 0, 0,
                "key-1", "{\"type\":\"x\"}", h, java.util.Optional.empty());
    }

    @Test
    void collectorKeepsOnlyOwnGroupsAndParsesHeaders() {
        assertThat(DeadLetterCollector.parse(dlt("basira-model", 1), Set.of("basira-biz"))).isNull();
        assertThat(DeadLetterCollector.parse(dlt(null, 1), Set.of("basira-biz"))).isNull();
        DeadLetterStore.Incoming in = DeadLetterCollector.parse(dlt("basira-biz-track", 7), Set.of("basira-biz", "basira-biz-track"));
        assertThat(in).isNotNull();
        assertThat(in.originalTopic()).isEqualTo("data.events");
        assertThat(in.originalPartition()).isEqualTo(2);
        assertThat(in.originalOffset()).isEqualTo(41L);
        assertThat(in.exceptionClass()).isEqualTo("java.lang.IllegalStateException");   // 取根因
        assertThat(in.headers()).containsOnlyKeys("event_id", "org_id");               // 不含 kafka_dlt-*
        assertThat(in.failedAt()).isEqualTo(Instant.ofEpochMilli(1_765_000_000_000L));

        assertThat(store.record(in)).isTrue();
        assertThat(store.record(in)).isFalse();                                          // 同一条重复收到
        List<Map<String, Object>> items = store.list("NEW", 10);
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).containsEntry("event_id", "EV-1").containsEntry("org_id", "ORG-A")
                .containsEntry("consumer_group", "basira-biz-track").doesNotContainKey("payload");
        assertThat(store.get((Long) items.get(0).get("id")).orElseThrow()).containsEntry("payload", "{\"type\":\"x\"}");
    }

    @Test
    void replayDiscardAndRecovery() {
        store.record(DeadLetterCollector.parse(dlt("g", 1), Set.of("g")));
        store.record(DeadLetterCollector.parse(dlt("g", 2), Set.of("g")));
        store.record(DeadLetterCollector.parse(dlt("g", 3), Set.of("g")));
        List<Long> ids = jdbc.queryForList("SELECT id FROM sdk_dead_letter ORDER BY dlt_offset", Long.class);

        // 失败：仍为 NEW，记下错误和次数
        DeadLetterStore.ReplayResult failed = store.replay(ids.get(0), "ACC-1", (t, h, p) -> {
            throw new IllegalStateException("still broken");
        }).orElseThrow();
        assertThat(failed.ok()).isFalse();
        assertThat(failed.error()).contains("still broken");
        assertThat(store.get(ids.get(0)).orElseThrow()).containsEntry("status", "NEW").containsEntry("replay_attempts", 1);

        // 成功：交给处理逻辑的是原主题、原消息头和内容
        List<Object> seen = new ArrayList<>();
        assertThat(store.replay(ids.get(0), "ACC-1", (t, h, p) -> seen.addAll(List.of(t, h, p))).orElseThrow().ok()).isTrue();
        assertThat(seen).containsExactly("data.events", Map.of("event_id", "EV-1", "org_id", "ORG-A"), "{\"type\":\"x\"}");
        assertThat(store.get(ids.get(0)).orElseThrow()).containsEntry("status", "REPLAYED").containsEntry("last_replay_error", null)
                .containsEntry("handled_by", "ACC-1");
        assertThat(store.replay(ids.get(0), "ACC-1", (t, h, p) -> { })).isEmpty();   // 已处理的不能再重放

        // 丢弃
        assertThat(store.discard(ids.get(1), "ACC-2", "测试数据，无需处理")).isTrue();
        assertThat(store.discard(ids.get(1), "ACC-2", "again")).isFalse();
        assertThat(store.replay(ids.get(1), "ACC-2", (t, h, p) -> { })).isEmpty();
        assertThat(store.counts()).containsEntry("NEW", 1).containsEntry("REPLAYED", 1).containsEntry("DISCARDED", 1);

        // 重放中途进程退出：超时后退回 NEW
        jdbc.update("UPDATE sdk_dead_letter SET status = 'REPLAYING', handled_at = now() - interval '1 hour' WHERE id = ?", ids.get(2));
        assertThat(store.releaseStuck(Duration.ofMinutes(10))).isEqualTo(1);
        assertThat(store.get(ids.get(2)).orElseThrow()).containsEntry("status", "NEW");

        // 处理过的保留期满后删除，NEW 不删
        Clock later = Clock.offset(Clock.systemUTC(), Duration.ofDays(31));
        assertThat(new DeadLetterStore(jdbc, new ObjectMapper(), later).purgeHandled(Duration.ofDays(30))).isEqualTo(2);
        assertThat(store.counts()).containsEntry("NEW", 1);
    }
}
