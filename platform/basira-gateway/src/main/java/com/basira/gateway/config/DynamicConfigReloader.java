package com.basira.gateway.config;

import com.basira.gateway.audit.GatewayMetrics;
import com.basira.gateway.filter.AdminGuardFilter;
import com.basira.gateway.ratelimit.RateLimitFilter;
import com.basira.gateway.route.RouteCatalog;
import com.basira.sdk.core.crypto.Digests;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySource;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.cloud.gateway.event.RefreshRoutesEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.stereotype.Component;

/**
 * 路由表、限流规则、管理接口来源网段的热更新。配置以 Git 仓库为准，经 Helm 写入 ConfigMap，挂载为文件；
 * 本类定时检查文件内容（ConfigMap 更新后约 1 分钟内文件被替换），变化时：
 * 以“当前环境 + 文件”重新绑定 {@code basira.gateway.*} → 校验（路径模式、限流规则、网段都能解析）→
 * 一次性替换白名单、限流、管理接口检查和路由。校验失败时保留原配置并记录错误。
 * 启动时文件由 {@code spring.config.import} 加载，本类只记录其内容摘要。
 */
@Component
public class DynamicConfigReloader implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DynamicConfigReloader.class);

    private final GatewayProperties props;
    private final ConfigurableEnvironment env;
    private final RouteCatalog catalog;
    private final RateLimitFilter rateLimits;
    private final AdminGuardFilter adminGuard;
    private final ApplicationEventPublisher publisher;
    private final GatewayMetrics metrics;
    private ScheduledExecutorService timer;
    private volatile String digest;

    public DynamicConfigReloader(GatewayProperties props, ConfigurableEnvironment env, RouteCatalog catalog,
                                 RateLimitFilter rateLimits, AdminGuardFilter adminGuard,
                                 ApplicationEventPublisher publisher, GatewayMetrics metrics) {
        this.props = props;
        this.env = env;
        this.catalog = catalog;
        this.rateLimits = rateLimits;
        this.adminGuard = adminGuard;
        this.publisher = publisher;
        this.metrics = metrics;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        String file = props.getDynamicConfig();
        if (file == null || file.isBlank()) {
            return;
        }
        digest = read(Path.of(file)).map(Digests::sha256Hex).orElse(null);
        timer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "gateway-config-reload");
            t.setDaemon(true);
            return t;
        });
        long ms = props.getDynamicConfigInterval().toMillis();
        timer.scheduleWithFixedDelay(this::check, ms, ms, TimeUnit.MILLISECONDS);
        log.info("Watching {} for gateway configuration changes", file);
    }

    /** 检查一次；文件变化时重新加载。返回是否应用了新配置。 */
    public boolean check() {
        try {
            Path path = Path.of(props.getDynamicConfig());
            var content = read(path);
            String d = content.map(Digests::sha256Hex).orElse(null);
            if (d == null || d.equals(digest)) {
                return false;
            }
            apply(content.get());
            digest = d;
            metrics.configReload(true);
            log.info("Gateway configuration reloaded from {}: {} service(s), {} rate limit rule(s)", path,
                    props.getServices().size(), props.getRateLimits().size());
            return true;
        } catch (RuntimeException e) {
            metrics.configReload(false);
            log.error("Gateway configuration not reloaded (keeping the current one): {}", e.toString());
            return false;
        }
    }

    /** 绑定、校验、替换。任何一步失败都抛异常，已生效的配置不变。 */
    void apply(String yaml) {
        List<PropertySource<?>> loaded;
        try {
            loaded = new YamlPropertySourceLoader().load("gateway-dynamic",
                    new ByteArrayResource(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid YAML: " + e.getMessage(), e);
        }
        List<ConfigurationPropertySource> sources = new ArrayList<>();
        loaded.forEach(ps -> sources.add(ConfigurationPropertySource.from(ps)));
        ConfigurationPropertySources.get(env).forEach(sources::add);
        GatewayProperties next = new Binder(sources, new PropertySourcesPlaceholdersResolver(env)).bind("basira.gateway", Bindable.of(GatewayProperties.class))
                .orElseThrow(() -> new IllegalArgumentException("basira.gateway missing"));
        for (var e : next.getServices().entrySet()) {
            if (e.getValue().getUri() == null || e.getValue().getUri().isBlank()) {
                throw new IllegalArgumentException("Service " + e.getKey() + " has no uri");
            }
            java.net.URI uri;
            try {
                uri = java.net.URI.create(e.getValue().getUri());
            } catch (IllegalArgumentException ex) {
                throw new IllegalArgumentException("Service " + e.getKey() + " has an invalid uri", ex);
            }
            if (!"http".equals(uri.getScheme()) && !"https".equals(uri.getScheme()) && !"lb".equals(uri.getScheme())) {
                throw new IllegalArgumentException("Service " + e.getKey() + " has an invalid uri");
            }
        }
        // 先在副本上校验（解析失败即抛出），再替换
        new RouteCatalog(next.getServices());
        RateLimitFilter.validate(next.getRateLimits());
        new com.basira.gateway.security.Cidrs(next.getAdmin().getAllowedCidrs());

        catalog.replace(next.getServices());
        rateLimits.reload(next.getRateLimits());
        adminGuard.reload(next.getAdmin());
        props.setServices(next.getServices());
        props.setRateLimits(next.getRateLimits());
        props.getAdmin().setAllowedCidrs(next.getAdmin().getAllowedCidrs());
        props.getAdmin().setRoles(next.getAdmin().getRoles());
        publisher.publishEvent(new RefreshRoutesEvent(this));
    }

    private static java.util.Optional<String> read(Path p) {
        try {
            return Files.isRegularFile(p) ? java.util.Optional.of(Files.readString(p)) : java.util.Optional.empty();
        } catch (IOException e) {
            return java.util.Optional.empty();
        }
    }

    @Override
    public void destroy() {
        if (timer != null) {
            timer.shutdownNow();
        }
    }
}
