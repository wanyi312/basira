package com.basira.source.adapter;

import java.util.List;
import java.util.Map;

/**
 * 一轮采集的结果。
 *
 * @param checkpoints 新的检查点（按 scope）；采集框架在所有条目处理完后才保存，处理中断时下一轮会重新取到这些条目
 * @param partialErrors 部分范围失败（如某个采集区域），本轮记为 PARTIAL
 * @param detail      写入健康状态详情，如当前使用的来源
 */
public record FetchResult(List<RawRecord> records, Map<String, Map<String, Object>> checkpoints,
                          List<String> partialErrors, Map<String, Object> detail) {

    public static FetchResult of(List<RawRecord> records, Map<String, Map<String, Object>> checkpoints) {
        return new FetchResult(records, checkpoints, List.of(), Map.of());
    }
}
