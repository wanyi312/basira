package com.basira.sdk.context;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.sdk.core.error.BasiraException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ContextHolderTest {

    private final BasiraContext orgA = BasiraContext.service("svc", "ORG-A", Set.of(), "t1");
    private final BasiraContext orgB = BasiraContext.service("svc", "ORG-B", Set.of(), "t2");

    @AfterEach
    void clear() {
        ContextHolder.clear();
    }

    @Test
    void requireFailsClosedWithoutContext() {
        assertThatThrownBy(ContextHolder::require).isInstanceOf(BasiraException.class).hasMessageContaining("组织上下文");
    }

    @Test
    void callWithRestoresPreviousContextEvenOnException() {
        ContextHolder.set(orgA);
        assertThat(ContextHolder.callWith(orgB, () -> ContextHolder.require().orgId())).isEqualTo("ORG-B");
        assertThatThrownBy(() -> ContextHolder.runWith(orgB, () -> {
            throw new IllegalStateException();
        })).isInstanceOf(IllegalStateException.class);
        assertThat(ContextHolder.require().orgId()).isEqualTo("ORG-A");
    }

    @Test
    void wrappedPoolsSeeSubmitterContextAndPooledThreadsDoNotLeakIt() throws Exception {
        ExecutorService pool = ContextExecutors.wrap(Executors.newFixedThreadPool(1));
        try {
            ContextHolder.set(orgA);
            assertThat(CompletableFuture.supplyAsync(() -> ContextHolder.require().orgId(), pool).get()).isEqualTo("ORG-A");
            ContextHolder.set(orgB);
            assertThat(CompletableFuture.supplyAsync(() -> ContextHolder.require().orgId(), pool).get()).isEqualTo("ORG-B");
            ContextHolder.clear();
            assertThat(CompletableFuture.supplyAsync(() -> ContextHolder.current().isPresent(), pool).get()).isFalse();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void consumerContextComesFromHeadersAndRunsAsService() {
        BasiraContext user = new BasiraContext("tr", ActorType.USER, "ACC-1", "ORG-A", OrgType.TENANT,
                Set.of("ROLE-1"), Set.of("biz.report:submit"), null, "SES-1", "10.0.0.1");
        Map<String, String> headers = MessageHeaders.fromContext(user, "EVT-1");
        BasiraContext consumer = MessageHeaders.toConsumerContext(headers, "model-engine", Set.of("data.machine:write"));
        assertThat(consumer.orgId()).isEqualTo("ORG-A");
        assertThat(consumer.isService()).isTrue();
        assertThat(consumer.permissions()).containsExactly("data.machine:write");
        assertThat(consumer.traceId()).isEqualTo("tr");
        assertThatThrownBy(() -> MessageHeaders.toConsumerContext(Map.of(), "x", Set.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
