package com.basira.sdk.task;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * 统一任务状态：QUEUED → RUNNING → SUCCEEDED / PARTIAL / FAILED / CANCELLED；FAILED、PARTIAL 可以重试回到 QUEUED。
 * PARTIAL 用于“可选步骤失败、主体结果可用”的情况（如模型引擎流水线）。
 */
public enum TaskStatus {
    QUEUED, RUNNING, SUCCEEDED, PARTIAL, FAILED, CANCELLED;

    private static final Map<TaskStatus, Set<TaskStatus>> NEXT = Map.of(
            QUEUED, EnumSet.of(RUNNING, CANCELLED),
            RUNNING, EnumSet.of(SUCCEEDED, PARTIAL, FAILED, CANCELLED),
            SUCCEEDED, EnumSet.noneOf(TaskStatus.class),
            PARTIAL, EnumSet.of(QUEUED),
            FAILED, EnumSet.of(QUEUED),
            CANCELLED, EnumSet.noneOf(TaskStatus.class));

    public boolean canMoveTo(TaskStatus next) {
        return NEXT.get(this).contains(next);
    }

    public boolean isTerminal() {
        return this == SUCCEEDED || this == CANCELLED;
    }
}
