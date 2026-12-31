package com.basira.source.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

/**
 * 一条原始记录。{@code payload} 原样保存（文本类信源上传到对象存储，作为原始层的一部分）。
 *
 * @param scope   采集范围（如采集区域 ID），没有时为 "-"
 * @param fetchedAt 信源给出的响应时间（没有时为采集时间）
 */
public record RawRecord(String scope, JsonNode payload, Instant fetchedAt) {
}
