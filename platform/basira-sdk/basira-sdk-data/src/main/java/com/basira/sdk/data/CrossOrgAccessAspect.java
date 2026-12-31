package com.basira.sdk.data;

import com.basira.sdk.context.ContextHolder;
import java.util.List;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.annotation.Order;

/** 排在事务切面之前，使事务开始取连接时已处于例外状态。 */
@Aspect
@Order(50)
public class CrossOrgAccessAspect {

    private final List<CrossOrgAccessListener> listeners;

    public CrossOrgAccessAspect(List<CrossOrgAccessListener> listeners) {
        this.listeners = List.copyOf(listeners);
    }

    @Around("@annotation(access)")
    public Object around(ProceedingJoinPoint pjp, CrossOrgAccess access) throws Throwable {
        var ctx = ContextHolder.require(); // 例外也必须有明确的操作人
        String method = ((MethodSignature) pjp.getSignature()).getMethod().toGenericString();
        listeners.forEach(l -> l.onCrossOrgAccess(ctx, method, access.reason()));
        Throwable[] failure = new Throwable[1];
        Object result = OrgBypass.call(() -> {
            try {
                return pjp.proceed();
            } catch (Throwable t) {
                failure[0] = t;
                return null;
            }
        });
        if (failure[0] != null) {
            throw failure[0];
        }
        return result;
    }
}
