package com.basira.source.track;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** 测试用。 */
public class MemoryTrackSink implements TrackSink {

    public record Batch(String trackKey, String trackKind, List<Map<String, Object>> points) {
    }

    public final List<Batch> batches = new CopyOnWriteArrayList<>();

    @Override
    public void send(String trackKey, String trackKind, List<Map<String, Object>> batch) {
        batches.add(new Batch(trackKey, trackKind, batch));
    }
}
