package com.basira.source.adapter;

import java.util.Map;

public record HealthProbe(boolean ok, long latencyMs, Integer httpStatus, String error, Map<String, Object> detail) {
}
