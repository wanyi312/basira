package com.basira.source.track;

import java.util.List;
import java.util.Map;

/** 航迹批次的去向：Kafka 主题 {@code source.track.batch}（按 track_key 分区），测试中为内存。 */
public interface TrackSink {

    String TOPIC = "source.track.batch";

    /** @param batch 一个 track_key 在一个批次窗口内的点（按时间排序） */
    void send(String trackKey, String trackKind, List<Map<String, Object>> batch);
}
