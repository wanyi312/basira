package com.basira.sdk.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.MessageHeaders;
import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.support.TransactionTemplate;

class OutboxTest {

    static final String DB = TestPostgres.createDatabase("sdkevent");

    static {
        try (var in = OutboxTest.class.getResourceAsStream("/basira/sdk-schema.sql")) {
            TestPostgres.execAsAdmin(DB, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    final javax.sql.DataSource ds = TestPostgres.appDataSource(DB);
    final JdbcTemplate jdbc = new JdbcTemplate(ds);
    final DataSourceTransactionManager txm = new DataSourceTransactionManager(ds);
    final TransactionTemplate tx = new TransactionTemplate(txm);
    final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    EventPublisher publisher;

    @BeforeEach
    void setUp() {
        new JdbcTemplate(TestPostgres.adminDataSource(DB)).execute("TRUNCATE sdk_outbox, sdk_consumed_event");
        // 通过代理启用 @Transactional(MANDATORY)
        ProxyFactory pf = new ProxyFactory(new EventPublisher(jdbc, json, "business-service", Clock.systemUTC()));
        pf.setProxyTargetClass(true);
        pf.addAdvice(new TransactionInterceptor(txm, new AnnotationTransactionAttributeSource()));
        publisher = (EventPublisher) pf.getProxy();
        ContextHolder.set(BasiraContext.service("business-service", "ORG-A", Set.of(), "trace-1"));
    }

    @AfterEach
    void clear() {
        ContextHolder.clear();
    }

    int outboxCount() {
        return jdbc.queryForObject("SELECT count(*) FROM sdk_outbox", Integer.class);
    }

    @Test
    void eventsAreWrittenOnlyWhenTheBusinessTransactionCommits() {
        tx.executeWithoutResult(s -> publisher.publish("biz.events", "RPT-1", "biz.report.published", Map.of("report_id", "RPT-1")));
        assertThat(outboxCount()).isEqualTo(1);
        tx.executeWithoutResult(s -> {
            publisher.publish("biz.events", "RPT-2", "biz.report.published", Map.of());
            s.setRollbackOnly();
        });
        assertThat(outboxCount()).isEqualTo(1);
        assertThatThrownBy(() -> publisher.publish("biz.events", null, "biz.report.published", Map.of()))
                .isInstanceOf(IllegalTransactionStateException.class);
        Map<String, Object> row = jdbc.queryForMap("SELECT headers::text h, payload::text p FROM sdk_outbox");
        assertThat((String) row.get("h")).contains("\"org_id\": \"ORG-A\"").contains("trace-1");
        assertThat((String) row.get("p")).contains("\"type\": \"biz.report.published\"").contains("RPT-1");
    }

    @Test
    void relayRetriesWithBackoffAndNeverGivesUpOnTransientFailures() {
        tx.executeWithoutResult(s -> publisher.publish("t", "k", "biz.x.done", Map.of()));
        AtomicInteger calls = new AtomicInteger();
        List<String> sent = new ArrayList<>();
        OutboxSender flaky = (topic, key, headers, payload) -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("broker down");
            }
            sent.add(topic + ":" + headers.get(MessageHeaders.EVENT_ID));
        };
        var relay = new OutboxRelay(jdbc, tx, flaky, json, Clock.systemUTC(), 10, 3);
        assertThat(relay.relayOnce()).isZero();
        assertThat(relay.relayOnce()).isZero(); // 退避期内不重试
        jdbc.update("UPDATE sdk_outbox SET next_attempt_at = now() - interval '1 second'");
        assertThat(relay.relayOnce()).isEqualTo(1);
        assertThat(sent).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT status FROM sdk_outbox", String.class)).isEqualTo("SENT");
        assertThat(relay.purgeSent(Duration.ZERO)).isEqualTo(1);

        tx.executeWithoutResult(s -> publisher.publish("t", "k", "biz.x.done", Map.of()));
        var broken = new OutboxRelay(jdbc, tx, (a, b, c, d) -> {
            throw new IllegalStateException("always");
        }, json, Clock.systemUTC(), 10, 2);
        for (int i = 0; i < 4; i++) {
            broken.relayOnce();
            jdbc.update("UPDATE sdk_outbox SET next_attempt_at = now() - interval '1 second'");
        }
        // 暂时性故障一直重试，不放弃（评审 Z58）
        assertThat(jdbc.queryForObject("SELECT status FROM sdk_outbox", String.class)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT attempts FROM sdk_outbox", Integer.class)).isEqualTo(4);
        assertThat(broken.stats()).containsEntry("PENDING", 1L).containsEntry("FAILED", 0L);

        // 消息本身有问题（如超过大小上限）才标记 FAILED；修复后可以重发
        var poison = new OutboxRelay(jdbc, tx, (a, b, c, d) -> {
            throw new IllegalStateException("send failed", new RecordTooLargeException());
        }, json, Clock.systemUTC(), 10, 2);
        poison.relayOnce();
        assertThat(jdbc.queryForObject("SELECT status FROM sdk_outbox", String.class)).isEqualTo("FAILED");
        assertThat(poison.unsent(10)).hasSize(1);
        assertThat(poison.retryFailed(null)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM sdk_outbox", String.class)).isEqualTo("PENDING");
    }

    /** 第 3 批实测第 24 项：消息队列恢复后，退避中的旧事件立即补发并按顺序发出，不让新事件长时间排在前面。 */
    @Test
    void recoveryReschedulesWaitingEventsInOrder() {
        jdbc.update("DELETE FROM sdk_outbox");
        java.util.concurrent.atomic.AtomicBoolean down = new java.util.concurrent.atomic.AtomicBoolean(true);
        List<String> sent = new ArrayList<>();
        OutboxSender kafka = (topic, key, headers, payload) -> {
            if (down.get()) {
                throw new IllegalStateException("broker down");
            }
            sent.add(key);
        };
        var relay = new OutboxRelay(jdbc, tx, kafka, json, Clock.systemUTC(), 10, 3);
        tx.executeWithoutResult(s -> publisher.publish("t", "e1", "biz.x.done", Map.of()));
        tx.executeWithoutResult(s -> publisher.publish("t", "e2", "biz.x.done", Map.of()));
        relay.relayOnce();
        jdbc.update("UPDATE sdk_outbox SET next_attempt_at = now() + interval '9 minutes'"); // 正在退避
        down.set(false);
        tx.executeWithoutResult(s -> publisher.publish("t", "e3", "biz.x.done", Map.of()));
        assertThat(relay.relayOnce()).isEqualTo(1);           // 恢复后第一条新事件发出
        assertThat(relay.relayOnce()).isEqualTo(2);           // 退避中的旧事件随即补发，不再等 9 分钟
        assertThat(sent).containsExactly("e3", "e1", "e2");
        assertThat(relay.stats()).containsEntry("PENDING", 0L);
    }

    /** 名字与 Kafka 的异常相同即可（SDK 不依赖 Kafka 客户端）。 */
    static final class RecordTooLargeException extends RuntimeException {
    }

    @Test
    void consumerProcessesEachEventOnceAndRetriesAfterFailure() {
        var consumer = new IdempotentConsumer(jdbc, tx, "notification-service", Set.of(), Clock.systemUTC());
        Map<String, String> headers = Map.of(MessageHeaders.EVENT_ID, "EVT-1", MessageHeaders.ORG_ID, "ORG-B");
        List<String> handled = new ArrayList<>();

        assertThatThrownBy(() -> consumer.consume("todo", headers, ctx -> {
            throw new IllegalStateException("transient");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(consumer.consume("todo", headers, ctx -> handled.add(ctx.orgId() + "/" + ctx.actorId()))).isTrue();
        assertThat(consumer.consume("todo", headers, ctx -> handled.add("again"))).isFalse();
        // 同一事件的另一个消费者独立处理
        assertThat(consumer.consume("push", headers, ctx -> handled.add("push"))).isTrue();
        assertThat(handled).containsExactly("ORG-B/notification-service", "push");
    }
}
