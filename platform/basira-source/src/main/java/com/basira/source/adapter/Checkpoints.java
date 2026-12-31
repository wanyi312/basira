package com.basira.source.adapter;

import java.util.Map;

/** 上次保存的检查点，按 scope。 */
public record Checkpoints(Map<String, Map<String, Object>> byScope) {

    public Map<String, Object> get(String scope) {
        return byScope.getOrDefault(scope, Map.of());
    }
}
