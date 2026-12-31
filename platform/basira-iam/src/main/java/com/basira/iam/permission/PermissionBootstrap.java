package com.basira.iam.permission;

import com.basira.sdk.security.PermissionDeclarations;
import com.basira.sdk.starter.BasiraProperties;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 本服务启动时直接注册自己的权限点（其他服务通过 /internal/permissions/register）。 */
@Component
public class PermissionBootstrap {

    private final PermissionRegistry registry;
    private final PermissionDeclarations declarations;
    private final BasiraProperties props;

    public PermissionBootstrap(PermissionRegistry registry, PermissionDeclarations declarations, BasiraProperties props) {
        this.registry = registry;
        this.declarations = declarations;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void registerOwn() {
        com.basira.iam.config.SystemContext.run(() -> registry.register(props.getServiceName(), declarations.all()));
    }
}
