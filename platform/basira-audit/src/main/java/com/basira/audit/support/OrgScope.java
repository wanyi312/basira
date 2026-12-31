package com.basira.audit.support;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 以本服务身份在指定组织下执行（不开启事务）。用于消费审计事件和定时任务。 */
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

    public void run(String orgId, Runnable action) {
        call(orgId, () -> {
            action.run();
            return null;
        });
    }
}
