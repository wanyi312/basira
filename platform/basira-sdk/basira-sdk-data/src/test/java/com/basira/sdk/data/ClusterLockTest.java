package com.basira.sdk.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.sdk.test.TestPostgres;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

/** 两个“实例”（两个连接池）同时执行同一任务：只有一个执行；异常时锁也会释放。 */
class ClusterLockTest {

    static final String DB = TestPostgres.createDatabase("sdklock");

    @Test
    void onlyOneInstanceRunsAJobAtATime() throws Exception {
        DataSource a = TestPostgres.appDataSource(DB);
        DataSource b = TestPostgres.appDataSource(DB);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger runs = new AtomicInteger();
        Thread first = new Thread(() -> ClusterLock.runAlone(a, "archive", () -> {
            runs.incrementAndGet();
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        first.start();
        assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(ClusterLock.runAlone(b, "archive", runs::incrementAndGet)).isFalse();   // 另一个实例在执行
        assertThat(ClusterLock.runAlone(b, "reconcile", () -> { })).isTrue();             // 不同任务互不影响
        release.countDown();
        first.join(10_000);
        assertThat(ClusterLock.runAlone(b, "archive", runs::incrementAndGet)).isTrue();    // 执行完即释放
        assertThat(runs.get()).isEqualTo(2);

        assertThatThrownBy(() -> ClusterLock.runAlone(a, "archive", () -> {
            throw new IllegalStateException("boom");
        })).hasMessage("boom");
        assertThat(ClusterLock.runAlone(b, "archive", () -> { })).isTrue();                // 异常时也释放
    }
}
