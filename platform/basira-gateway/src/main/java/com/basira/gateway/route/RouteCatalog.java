package com.basira.gateway.route;

import com.basira.gateway.config.GatewayProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.server.PathContainer;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

/**
 * 白名单路由表：外部路径 {@code /api/<服务>/<服务内路径>} 只有命中某个服务的已登记路径时才被转发。
 * 任何服务的 {@code /internal/**} 都不放行，即使配置写错。
 */
public final class RouteCatalog {

    public static final String PREFIX = "/api/";

    /** 命中结果。 */
    public record Match(String service, String innerPath, RouteGroup group) {
    }

    private record Entry(PathPattern pattern, RouteGroup group) {
    }

    private static final PathPatternParser PARSER = PathPatternParser.defaultInstance;

    private volatile Map<String, List<Entry>> byService = Map.of();

    public RouteCatalog(Map<String, GatewayProperties.Service> services) {
        replace(services);
    }

    /** 整体替换路由表（配置热更新）；解析失败时抛异常，原路由表不变。 */
    public void replace(Map<String, GatewayProperties.Service> services) {
        Map<String, List<Entry>> next = new LinkedHashMap<>();
        services.forEach((name, s) -> {
            List<Entry> entries = new ArrayList<>();
            // 先公开、再管理、最后工作台：同一路径被登记在多个分组时取更严格的处理（公开路径通常是精确的）
            s.getPublicPaths().forEach(p -> entries.add(new Entry(PARSER.parse(p), RouteGroup.PUBLIC)));
            s.getAdminPaths().forEach(p -> entries.add(new Entry(PARSER.parse(p), RouteGroup.ADMIN)));
            s.getWorkbenchPaths().forEach(p -> entries.add(new Entry(PARSER.parse(p), RouteGroup.WORKBENCH)));
            next.put(name, List.copyOf(entries));
        });
        byService = java.util.Collections.unmodifiableMap(next);
    }

    public Optional<Match> match(String externalPath) {
        if (externalPath == null || !externalPath.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String rest = externalPath.substring(PREFIX.length());
        int slash = rest.indexOf('/');
        if (slash <= 0) {
            return Optional.empty();
        }
        String service = rest.substring(0, slash);
        String inner = rest.substring(slash);
        List<Entry> entries = byService.get(service);
        if (entries == null || rejected(inner)) {
            return Optional.empty();
        }
        PathContainer path = PathContainer.parsePath(inner);
        for (Entry e : entries) {
            if (e.pattern().matches(path)) {
                return Optional.of(new Match(service, inner, e.group()));
            }
        }
        return Optional.empty();
    }

    /**
     * 一律拒绝的路径：任何服务的 {@code /internal/**}；以及编码的斜杠或反斜杠、点段、分号参数，
     * 防止用这些写法让网关和下游对路径的理解不一致，从而绕过白名单。参数为原始（未解码）路径。
     */
    static boolean rejected(String inner) {
        String normalized = inner.toLowerCase(java.util.Locale.ROOT).replaceAll("/{2,}", "/");
        return normalized.equals("/internal") || normalized.startsWith("/internal/")
                || normalized.contains("%2f") || normalized.contains("%5c") || normalized.contains("%2e")
                || normalized.contains("%25") || normalized.contains("\\") || normalized.contains("/../")
                || normalized.endsWith("/..") || normalized.contains("/./") || normalized.contains(";");
    }
}
