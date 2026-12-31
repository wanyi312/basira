package com.basira.source.collect;

import com.basira.source.config.SourceProperties;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 为每轮采集创建受控的 HTTP 客户端；限速器按信源保留，跨轮次生效。所有请求经出口代理（配置时）。 */
public class EgressFactory {

    private final HttpClient http;
    private final SourceProperties.Egress cfg;
    private final Clock clock;
    private final Map<String, RateLimiter> limiters = new ConcurrentHashMap<>();

    public EgressFactory(SourceProperties.Egress cfg, Clock clock) {
        this.cfg = cfg;
        this.clock = clock;
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(cfg.getConnectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER);
        if (cfg.getProxy() != null && !cfg.getProxy().isBlank()) {
            String[] hp = cfg.getProxy().split(":");
            b.proxy(ProxySelector.of(new InetSocketAddress(hp[0], Integer.parseInt(hp[1]))));
        }
        this.http = b.build();
    }

    public EgressHttpClient forSource(SourceRecord s) {
        int rate = s.rateLimitPerMin() == null ? 0 : s.rateLimitPerMin();
        RateLimiter limiter = limiters.compute(s.id(), (k, cur) ->
                cur != null && cur.perMinute() == rate ? cur : new RateLimiter(rate, clock));
        return new EgressHttpClient(http, s.egressDomains(), limiter, cfg.getRequestTimeout(), cfg.getMaxResponseBytes(), clock);
    }
}
