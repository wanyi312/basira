package com.basira.model.capability;

import java.util.Map;

/**
 * 步骤结果。{@code skipped} 表示步骤不需要执行（如原文已是目标语种），作业照常继续。
 * {@code units} 计入用量与日配额（令牌数、音频秒数）；{@code metrics} 记录结构校验丢弃的条数等。
 */
public record StepResult(Map<String, Object> output, long units, Map<String, Object> metrics, Integer promptVersion,
                         boolean skipped) {

    public static StepResult of(Map<String, Object> output, long units, Map<String, Object> metrics, Integer promptVersion) {
        return new StepResult(output, units, metrics, promptVersion, false);
    }

    public static StepResult skip(String reason) {
        return new StepResult(Map.of("skipped", reason), 0, Map.of(), null, true);
    }
}
