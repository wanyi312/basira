package com.basira.sdk.security;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.ErrorCode;
import com.basira.sdk.core.error.SdkErrors;
import java.util.Arrays;
import java.util.List;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.core.annotation.Order;

/** 执行 {@link RequirePermission} 和 {@link ServiceOnly}。排在事务之前，拒绝时不会开启事务。 */
@Aspect
@Order(100)
public class PermissionAspect {

    private final List<AccessDeniedListener> listeners;

    public PermissionAspect(List<AccessDeniedListener> listeners) {
        this.listeners = List.copyOf(listeners);
    }

    @Around("@annotation(com.basira.sdk.security.RequirePermission)")
    public Object checkPermission(ProceedingJoinPoint pjp) throws Throwable {
        String[] codes = ((MethodSignature) pjp.getSignature()).getMethod().getAnnotation(RequirePermission.class).value();
        BasiraContext ctx = ContextHolder.require();
        String code = Arrays.stream(codes).filter(ctx::hasPermission).findFirst().orElse(null);
        if (code == null) {
            throw deny(ctx, String.join("|", codes), SdkErrors.PERMISSION_DENIED, "missing permission");
        }
        if (ctx.isDelegated() && !ctx.delegation().allowsResource(Permissions.resourceOf(code))) {
            throw deny(ctx, code, SdkErrors.DELEGATION_SCOPE, "outside delegation scope");
        }
        return pjp.proceed();
    }

    @Around("@annotation(com.basira.sdk.security.ServiceOnly) || @within(com.basira.sdk.security.ServiceOnly)")
    public Object checkService(ProceedingJoinPoint pjp) throws Throwable {
        MethodSignature sig = (MethodSignature) pjp.getSignature();
        ServiceOnly ann = AnnotatedElementUtils.findMergedAnnotation(sig.getMethod(), ServiceOnly.class);
        if (ann == null) {
            ann = AnnotatedElementUtils.findMergedAnnotation(pjp.getTarget().getClass(), ServiceOnly.class);
        }
        BasiraContext ctx = ContextHolder.require();
        boolean allowed = ctx.isService()
                && (ann == null || ann.value().length == 0 || Arrays.asList(ann.value()).contains(ctx.actorId()));
        if (!allowed) {
            throw deny(ctx, "service-only:" + sig.getMethod().getName(), SdkErrors.PERMISSION_DENIED, "service only");
        }
        return pjp.proceed();
    }

    private BasiraException deny(BasiraContext ctx, String permission, ErrorCode code, String reason) {
        for (AccessDeniedListener l : listeners) {
            try {
                l.onDenied(ctx, permission, reason);
            } catch (RuntimeException ignored) {
                // 审计失败不能改变拒绝结果
            }
        }
        return new BasiraException(code);
    }
}
