package com.basira.source.collect;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** 一行 {@code src_source}。 */
public record SourceRecord(String id, String type, String adapter, String name, String mode, JsonNode config,
                           String credentialRef, List<String> egressDomains, int scheduleSeconds, Integer rateLimitPerMin,
                           Integer dailyCallLimit, char reliability, String status, JsonNode statusDetail, Instant statusChangedAt,
                           boolean enabled, Instant nextRunAt, int consecutiveFailures, Instant lastSuccessAt,
                           Instant lastItemAt, int version) {

    public Duration period() {
        return Duration.ofSeconds(scheduleSeconds);
    }
}
