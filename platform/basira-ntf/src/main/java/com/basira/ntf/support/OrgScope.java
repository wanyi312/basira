package com.basira.ntf.support;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 以本服务身份、在指定组织下，用新的事务（新的数据库连接）执行一段逻辑。
 * 行级安全的组织在取得连接时设置，所以切换组织必须换连接：外层事务暂停，内层提交后外层继续。
 * <p>
 * 只用于事件本身就跨两个组织的场景：跨组织授权（来源组织审批通过，通知目标组织）、
 * 配额用尽（通知该组织的管理员和平台的系统管理员）。调用处都要写明原因。
 */
@Component
public class OrgScope {

    private final TransactionTemplate requiresNew;
    private final String serviceName;

    public OrgScope(PlatformTransactionManager tm,
                    @org.springframework.beans.factory.annotation.Value("${basira.service-name}") String serviceName) {
        this.requiresNew = new TransactionTemplate(tm);
        this.requiresNew.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.serviceName = serviceName;
    }

    public <T> T call(String orgId, Supplier<T> action) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        BasiraContext ctx = BasiraContext.service(serviceName, orgId, java.util.Set.of(), traceId);
        return ContextHolder.callWith(ctx, () -> requiresNew.execute(s -> action.get()));
    }

    public void run(String orgId, Runnable action) {
        call(orgId, () -> {
            action.run();
            return null;
        });
    }
}
