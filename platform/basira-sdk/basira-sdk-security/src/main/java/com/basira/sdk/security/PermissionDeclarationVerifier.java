package com.basira.sdk.security;

import java.util.Set;
import java.util.TreeSet;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.context.ApplicationContext;
import org.springframework.util.ReflectionUtils;

/** 启动时检查：每个 {@link RequirePermission} 用到的权限点都已声明，拼错的权限点不会在运行时被悄悄放行或拒绝。 */
public class PermissionDeclarationVerifier implements SmartInitializingSingleton {

    private final ApplicationContext context;
    private final PermissionDeclarations declarations;

    public PermissionDeclarationVerifier(ApplicationContext context, PermissionDeclarations declarations) {
        this.context = context;
        this.declarations = declarations;
    }

    @Override
    public void afterSingletonsInstantiated() {
        Set<String> undeclared = new TreeSet<>();
        for (String name : context.getBeanDefinitionNames()) {
            Class<?> type = context.getType(name);
            if (type == null) {
                continue;
            }
            Class<?> target = AopUtils.isAopProxy(type) ? AopUtils.getTargetClass(context.getBean(name)) : type;
            ReflectionUtils.doWithMethods(target, m -> {
                RequirePermission rp = m.getAnnotation(RequirePermission.class);
                if (rp != null) {
                    for (String code : rp.value()) {
                        if (!declarations.isDeclared(code)) {
                            undeclared.add(code + " (" + target.getSimpleName() + "#" + m.getName() + ")");
                        }
                    }
                }
            });
        }
        if (!undeclared.isEmpty()) {
            throw new IllegalStateException("Permissions used but not declared in permissions.yml: " + undeclared);
        }
    }
}
