package com.basira.sdk.web;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** 单实例或测试使用。不处理过期（测试场景足够）。 */
public class InMemoryIdempotencyStore implements IdempotencyStore {

    private static final StoredResponse IN_PROGRESS = new StoredResponse(0, null, null);
    private final Map<String, StoredResponse> map = new ConcurrentHashMap<>();

    @Override
    public boolean tryStart(String key, Duration ttl) {
        return map.putIfAbsent(key, IN_PROGRESS) == null;
    }

    @Override
    public Optional<StoredResponse> completed(String key) {
        StoredResponse r = map.get(key);
        return r == null || r == IN_PROGRESS ? Optional.empty() : Optional.of(r);
    }

    @Override
    public void complete(String key, StoredResponse response, Duration ttl) {
        map.put(key, response);
    }

    @Override
    public void release(String key) {
        map.remove(key);
    }
}
