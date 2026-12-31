package com.basira.data.support;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 以本服务身份在指定组织下执行（不开启事务）。用于后台任务：清理过期登记、发出依据变化事件。 */
@Component
public class OrgScope {

    private final String serviceName;

    public OrgScope(@Value("${basira.service-name}") String serviceName) {
        this.serviceName = serviceName;
    }

    public <T> T call(String orgId, Supplier<T> action) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        BasiraContext ctx = BasiraContext.service(serviceName, orgId, Set.of(), traceId);
        return ContextHolder.callWith(ctx, action::get);
    }

    /** 同 {@link #call}，带指定的权限点（例如在公共组织下写入需要 data.public:write）。 */
    public <T> T callWith(String orgId, Set<String> permissions, Supplier<T> action) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        BasiraContext ctx = BasiraContext.service(serviceName, orgId, permissions, traceId);
        return ContextHolder.callWith(ctx, action::get);
    }

    public void run(String orgId, Runnable action) {
        call(orgId, () -> {
            action.run();
            return null;
        });
    }
}
