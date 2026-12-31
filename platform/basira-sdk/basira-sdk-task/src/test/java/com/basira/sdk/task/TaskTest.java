package com.basira.sdk.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.sdk.core.error.BasiraException;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TaskTest {

    final Instant t0 = Instant.parse("2026-12-12T00:00:00Z");

    @Test
    void lifecycleWithRetryUntilMaxAttempts() {
        Task t = Task.queued("T-1", "ORG-A", "asr.transcribe", "ACC-1", 2, t0);
        t = t.moveTo(TaskStatus.RUNNING, t0).withProgress(40).withProgress(30);
        assertThat(t.progress()).isEqualTo(40);
        t = t.fail("ME-UNAVAIL-0001", "no provider", t0);
        assertThat(t.errorCode()).isEqualTo("ME-UNAVAIL-0001");
        t = t.moveTo(TaskStatus.QUEUED, t0);
        assertThat(t.errorCode()).isNull();
        assertThat(t.progress()).isZero();
        t = t.moveTo(TaskStatus.RUNNING, t0).fail("X", "again", t0);
        assertThat(t.attempts()).isEqualTo(2);
        Task exhausted = t;
        assertThatThrownBy(() -> exhausted.moveTo(TaskStatus.QUEUED, t0)).isInstanceOf(BasiraException.class);
    }

    @Test
    void illegalTransitionsAreRejected() {
        Task t = Task.queued("T-1", "ORG-A", "x", "ACC-1", 3, t0);
        assertThatThrownBy(() -> t.moveTo(TaskStatus.SUCCEEDED, t0)).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> t.withProgress(10)).isInstanceOf(BasiraException.class);
        Task done = t.moveTo(TaskStatus.RUNNING, t0).moveTo(TaskStatus.SUCCEEDED, t0);
        assertThat(done.progress()).isEqualTo(100);
        assertThatThrownBy(() -> done.moveTo(TaskStatus.QUEUED, t0)).isInstanceOf(BasiraException.class);
    }
}
