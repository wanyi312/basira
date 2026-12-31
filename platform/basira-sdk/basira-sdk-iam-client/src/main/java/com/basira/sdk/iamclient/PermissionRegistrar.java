package com.basira.sdk.iamclient;

import com.basira.sdk.security.PermissionDeclaration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 服务启动后向账号权限服务注册本服务的权限点。在后台线程中执行，失败时按 2、4、8……最多 60 秒的间隔重试，
 * 不阻塞启动。注册成功后触发一次权限快照拉取，使预置角色的新权限立即生效。
 */
public final class PermissionRegistrar {

    private static final Logger log = LoggerFactory.getLogger(PermissionRegistrar.class);

    private final IamClient client;
    private final ServiceTokenProvider tokens;
    private final List<PermissionDeclaration> declarations;
    private final Runnable afterRegistered;
    private final AtomicBoolean registered = new AtomicBoolean();
    private volatile Thread worker;

    /**
     * @param serviceName  本服务名称，只注册以其前缀开头的权限点（{@code basira-biz} → {@code biz.}）
     * @param declarations 类路径上声明的全部权限点
     */
    public PermissionRegistrar(IamClient client, ServiceTokenProvider tokens, String serviceName,
                               List<PermissionDeclaration> declarations, Runnable afterRegistered) {
        this.client = client;
        this.tokens = tokens;
        String prefix = prefixOf(serviceName);
        this.declarations = declarations.stream().filter(d -> d.code().startsWith(prefix)).toList();
        // 类路径上可能有其他服务的 permissions.yml（例如依赖的模块），只注册本服务前缀的；被过滤掉的列出来，前缀写错时一眼能看到
        List<String> skipped = declarations.stream().map(PermissionDeclaration::code).filter(c -> !c.startsWith(prefix)).toList();
        if (!skipped.isEmpty()) {
            log.warn("Permissions not registered for {} (prefix must be {}): {}", serviceName, prefix, skipped);
        }
        this.afterRegistered = afterRegistered;
    }

    public List<PermissionDeclaration> declarations() {
        return declarations;
    }

    public boolean isRegistered() {
        return registered.get();
    }

    /** 同步注册一次，失败时抛出异常。 */
    public long registerOnce() {
        long version = tokens.call(t -> client.registerPermissions(declarations, t));
        registered.set(true);
        log.info("Registered {} permissions, snapshot version {}", declarations.size(), version);
        afterRegistered.run();
        return version;
    }

    public void startInBackground() {
        if (declarations.isEmpty()) {
            registered.set(true);
            return;
        }
        worker = Thread.ofVirtual().name("basira-permission-registrar").start(() -> {
            long delay = 2000;
            while (!registered.get() && !Thread.currentThread().isInterrupted()) {
                try {
                    registerOnce();
                } catch (RuntimeException e) {
                    log.warn("Permission registration failed, retrying in {} ms: {}", delay, e.toString());
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    }
                    delay = Math.min(delay * 2, 60_000);
                }
            }
        });
    }

    public void stop() {
        Thread t = worker;
        if (t != null) {
            t.interrupt();
        }
    }

    /** 服务名到权限点前缀，与账号权限服务的规则一致：{@code basira-iam} → {@code iam.}，{@code data-service} → {@code data.}。 */
    /**
     * 服务的权限点前缀：服务名去掉 {@code basira-} 后的第一段，例如 basira-biz → {@code biz.}。
     * 模型引擎服务（basira-model）的权限点域为 {@code me}（《模型引擎服务详细设计》第 9 章）。
     */
    public static String prefixOf(String service) {
        String s = service.startsWith("basira-") ? service.substring(7) : service;
        int dash = s.indexOf('-');
        String domain = dash > 0 ? s.substring(0, dash) : s;
        return ("model".equals(domain) ? "me" : domain) + ".";
    }
}
