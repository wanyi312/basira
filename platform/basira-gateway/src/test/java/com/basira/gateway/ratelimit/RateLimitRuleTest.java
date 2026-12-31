package com.basira.gateway.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.gateway.config.GatewayProperties;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.PathContainer;

class RateLimitRuleTest {

    @Test
    void excludedPathsAreNotCountedByTheBroadRule() {
        GatewayProperties.RateLimit r = new GatewayProperties.RateLimit();
        r.setName("account");
        r.setPaths(List.of("/api/**"));
        r.setExcludePaths(List.of("/api/source/situation/tiles/**"));
        r.setRate(20);
        RateLimitFilter.Rule rule = RateLimitFilter.compile(r);
        assertThat(rule.applies("GET", PathContainer.parsePath("/api/biz/overview"))).isTrue();
        assertThat(rule.applies("GET", PathContainer.parsePath("/api/source/situation/tiles/3/5/3.png"))).isFalse();
        assertThat(rule.applies("GET", PathContainer.parsePath("/api/source/situation/live-data/fast"))).isTrue();
    }
}
