package com.basira.sdk.security;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/** 读取类路径上所有的 {@code permissions.yml}。同一个权限点被声明两次且内容不同时启动失败。 */
public final class PermissionDeclarations {

    private final Map<String, PermissionDeclaration> byCode;

    private PermissionDeclarations(Map<String, PermissionDeclaration> byCode) {
        this.byCode = Map.copyOf(byCode);
    }

    public static PermissionDeclarations loadFromClasspath(ClassLoader cl) {
        try {
            Resource[] resources = new PathMatchingResourcePatternResolver(cl).getResources("classpath*:permissions.yml");
            Map<String, PermissionDeclaration> all = new LinkedHashMap<>();
            for (Resource r : resources) {
                try (InputStream in = r.getInputStream()) {
                    for (PermissionDeclaration d : parse(in)) {
                        PermissionDeclaration prev = all.putIfAbsent(d.code(), d);
                        if (prev != null && !prev.equals(d)) {
                            throw new IllegalStateException("Conflicting declarations for " + d.code());
                        }
                    }
                }
            }
            return new PermissionDeclarations(all);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read permissions.yml", e);
        }
    }

    @SuppressWarnings("unchecked")
    static List<PermissionDeclaration> parse(InputStream in) {
        Object root = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        List<PermissionDeclaration> out = new ArrayList<>();
        if (root instanceof Map<?, ?> m && m.get("permissions") instanceof List<?> list) {
            for (Object o : list) {
                Map<String, Object> p = (Map<String, Object>) o;
                out.add(new PermissionDeclaration(
                        (String) p.get("code"), (String) p.get("name"), (String) p.get("scope"),
                        Boolean.TRUE.equals(p.get("org_grantable")), Boolean.TRUE.equals(p.get("sensitive")),
                        p.get("preset") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of()));
            }
        }
        return out;
    }

    public boolean isDeclared(String code) {
        return byCode.containsKey(code);
    }

    public PermissionDeclaration get(String code) {
        return byCode.get(code);
    }

    public List<PermissionDeclaration> all() {
        return List.copyOf(byCode.values());
    }
}
