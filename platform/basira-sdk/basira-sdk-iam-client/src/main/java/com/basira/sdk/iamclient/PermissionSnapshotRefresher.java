package com.basira.sdk.iamclient;

import com.basira.sdk.security.SnapshotPermissionResolver;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 定时从账号权限服务拉取权限快照；收到 {@code iam.permission.snapshot-changed} 事件时立即拉取（{@link #refreshNow}）。
 * 第一次拉取成功之前，所有角色都没有权限（fail closed），{@link #isLoaded()} 为 false，服务应报告为未就绪。
 */
public final class PermissionSnapshotRefresher implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PermissionSnapshotRefresher.class);

    private final SnapshotPermissionResolver resolver;
    private final Duration interval;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "basira-permission-snapshot");
        t.setDaemon(true);
        return t;
    });
    private volatile boolean loaded;

    public PermissionSnapshotRefresher(SnapshotPermissionResolver resolver, Duration interval) {
        this.resolver = resolver;
        this.interval = interval;
    }

    public void start() {
        // 未加载前每 2 秒重试一次，加载后按配置的间隔
        scheduler.schedule(this::tick, 0, TimeUnit.MILLISECONDS);
    }

    private void tick() {
        refreshQuietly();
        long next = loaded ? interval.toMillis() : 2000;
        if (!scheduler.isShutdown()) {
            scheduler.schedule(this::tick, next, TimeUnit.MILLISECONDS);
        }
    }

    /** 立即异步拉取一次。 */
    public void refreshNow() {
        if (!scheduler.isShutdown()) {
            scheduler.execute(this::refreshQuietly);
        }
    }

    /** 同步拉取一次，失败时记录日志，不抛异常。 */
    public boolean refreshQuietly() {
        try {
            long before = resolver.version();
            resolver.refresh();
            if (resolver.version() > 0) {
                loaded = true;
            }
            if (resolver.version() != before) {
                log.info("Permission snapshot updated: {} -> {}", before, resolver.version());
            }
            return true;
        } catch (RuntimeException e) {
            log.warn("Permission snapshot refresh failed (local version {}): {}", resolver.version(), e.toString());
            return false;
        }
    }

    public boolean isLoaded() {
        return loaded;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
