package com.basira.gateway.audit;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * 网关自定义指标（Prometheus 名称）：
 * <ul>
 *   <li>{@code basira_gateway_rejected_total{code}}：网关自己拒绝的请求，按错误码（白名单、令牌、管理接口、限流、熔断等）；</li>
 *   <li>{@code basira_gateway_rate_limited_total{rule}}：按限流规则；</li>
 *   <li>{@code basira_gateway_config_reloads_total{outcome}}：配置热更新成功、失败次数。</li>
 * </ul>
 * 请求量、延迟、熔断状态由框架自带指标提供。
 */
@Component
public class GatewayMetrics {

    /** 供静态的 {@code ErrorWriter} 使用；应用启动前为全局注册表。 */
    private static volatile MeterRegistry shared = Metrics.globalRegistry;

    private final MeterRegistry registry;

    public GatewayMetrics(ObjectProvider<MeterRegistry> registry) {
        this.registry = registry.getIfAvailable(SimpleMeterRegistry::new);
        shared = this.registry;
    }

    public void rateLimited(String rule) {
        Counter.builder("basira.gateway.rate_limited").description("Requests rejected by rate limit rule")
                .tag("rule", rule == null ? "" : rule).register(registry).increment();
    }

    public void configReload(boolean ok) {
        Counter.builder("basira.gateway.config_reloads").description("Dynamic configuration reloads")
                .tag("outcome", ok ? "success" : "failure").register(registry).increment();
    }

    /** 由 {@code ErrorWriter} 调用（静态方法）。 */
    public static void rejected(String code) {
        Counter.builder("basira.gateway.rejected").description("Requests rejected by the gateway")
                .tag("code", code).register(shared).increment();
    }

    public MeterRegistry registry() {
        return registry;
    }
}
