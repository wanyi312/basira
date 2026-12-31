package com.basira.sdk.task;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import java.time.Instant;
import java.util.Map;

/**
 * 统一异步任务模型（不可变）。表结构见《账号权限服务与公共SDK详细设计》2.8；状态变化只能通过 {@link #moveTo} 进行。
 */
public record Task(
        String id,
        String orgId,
        String type,
        TaskStatus status,
        int progress,
        int attempts,
        int maxAttempts,
        String errorCode,
        String errorMessage,
        String createdBy,
        Instant createdAt,
        Instant startedAt,
        Instant finishedAt,
        int version) {

    public Task {
        if (progress < 0 || progress > 100) {
            throw new IllegalArgumentException("progress must be 0-100");
        }
    }

    public static Task queued(String id, String orgId, String type, String createdBy, int maxAttempts, Instant now) {
        return new Task(id, orgId, type, TaskStatus.QUEUED, 0, 0, maxAttempts, null, null, createdBy, now, null, null, 1);
    }

    public Task moveTo(TaskStatus next, Instant now) {
        if (!status.canMoveTo(next)) {
            throw new BasiraException(SdkErrors.ILLEGAL_STATE_TRANSITION,
                    Msg.of("sdk.task.illegal_transition", status, next), Map.of("task", id));
        }
        if (next == TaskStatus.QUEUED && attempts >= maxAttempts) {
            throw new BasiraException(SdkErrors.ILLEGAL_STATE_TRANSITION, Msg.of("sdk.task.max_attempts"), Map.of("task", id));
        }
        int newAttempts = next == TaskStatus.RUNNING ? attempts + 1 : attempts;
        Instant started = next == TaskStatus.RUNNING ? now : startedAt;
        Instant finished = next == TaskStatus.QUEUED || next == TaskStatus.RUNNING ? null : now;
        int newProgress = next == TaskStatus.SUCCEEDED ? 100 : (next == TaskStatus.QUEUED ? 0 : progress);
        String ec = next == TaskStatus.QUEUED || next == TaskStatus.RUNNING ? null : errorCode;
        String em = next == TaskStatus.QUEUED || next == TaskStatus.RUNNING ? null : errorMessage;
        return new Task(id, orgId, type, next, newProgress, newAttempts, maxAttempts, ec, em, createdBy, createdAt,
                started, finished, version + 1);
    }

    public Task fail(String code, String message, Instant now) {
        Task t = moveTo(TaskStatus.FAILED, now);
        return new Task(t.id, t.orgId, t.type, t.status, t.progress, t.attempts, t.maxAttempts, code, message,
                t.createdBy, t.createdAt, t.startedAt, t.finishedAt, t.version);
    }

    public Task withProgress(int value) {
        if (status != TaskStatus.RUNNING) {
            throw new BasiraException(SdkErrors.ILLEGAL_STATE_TRANSITION, Msg.of("sdk.task.progress_not_running"));
        }
        return new Task(id, orgId, type, status, Math.max(progress, value), attempts, maxAttempts, errorCode,
                errorMessage, createdBy, createdAt, startedAt, finishedAt, version + 1);
    }
}
