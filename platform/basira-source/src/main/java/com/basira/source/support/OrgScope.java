package com.basira.source.support;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 以本服务身份在指定组织下执行（不开启事务）。用于后台任务：采集（PUBLIC）、上传校验（上传人所在组织）。
 * 行级安全的组织在取得连接时设置，调用方不能处在另一个组织的事务中。
 */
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
