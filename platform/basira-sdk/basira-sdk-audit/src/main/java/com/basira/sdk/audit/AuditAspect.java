package com.basira.sdk.audit;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.OperationReason;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.security.PermissionDeclaration;
import com.basira.sdk.security.PermissionDeclarations;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.springframework.context.expression.MethodBasedEvaluationContext;
import org.springframework.core.DefaultParameterNameDiscoverer;
import org.springframework.core.annotation.Order;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 执行 {@link Audited}。排在权限切面之后、事务切面之前：敏感事件在事务提交前写入 outbox。
 * 被权限切面拒绝的调用不会到达这里，由 {@link AuditingAccessDeniedListener} 单独记录。
 */
@Aspect
@Order(150)
public class AuditAspect {

    private final AuditEvents events;
    private final AuditSink sink;
    private final PermissionDeclarations declarations;
    private final SpelExpressionParser parser = new SpelExpressionParser();
    private final DefaultParameterNameDiscoverer names = new DefaultParameterNameDiscoverer();

    private final TransactionTemplate tx;

    public AuditAspect(AuditEvents events, AuditSink sink, PermissionDeclarations declarations) {
        this(events, sink, declarations, null);
    }

    public AuditAspect(AuditEvents events, AuditSink sink, PermissionDeclarations declarations, TransactionTemplate tx) {
        this.tx = tx;
        this.events = events;
        this.sink = sink;
        this.declarations = declarations;
    }

    @Around("@annotation(audited)")
    public Object around(ProceedingJoinPoint pjp, Audited audited) throws Throwable {
        BasiraContext ctx = ContextHolder.require();
        PermissionDeclaration decl = declarations.get(audited.action());
        boolean sensitive = audited.sensitive() || (decl != null && decl.sensitive());
        try {
            if (!sensitive) {
                Object result = pjp.proceed();
                sink.sendAsync(success(ctx, pjp, audited, result, false));
                return result;
            }
            // 敏感操作：审计记录与业务写在同一个事务中。本切面位于事务切面外层，
            // 所以在这里开启（或加入）事务，把业务方法和审计写入包在一起
            if (tx == null) {
                throw new IllegalStateException("Sensitive audit needs a TransactionTemplate: " + audited.action());
            }
            return tx.execute(status -> {
                try {
                    Object result = pjp.proceed();
                    sink.sendInTransaction(success(ctx, pjp, audited, result, true));
                    return result;
                } catch (RuntimeException | Error e) {
                    throw e;
                } catch (Throwable t) {
                    throw new CheckedWrapper(t);
                }
            });
        } catch (CheckedWrapper w) {
            fail(ctx, pjp, audited, w.getCause(), sensitive);
            throw w.getCause();
        } catch (Throwable t) {
            // 失败时业务事务会回滚，outbox 也随之回滚，所以失败一律在独立事务中发送
            fail(ctx, pjp, audited, t, sensitive);
            throw t;
        }
    }

    private AuditEvent success(BasiraContext ctx, ProceedingJoinPoint pjp, Audited audited, Object result, boolean sensitive) {
        return events.build(ctx, ctx.orgId(), audited.action(), audited.objectType(),
                objectId(pjp, audited, result), AuditEvent.Outcome.SUCCESS, OperationReason.current(), null, level(sensitive));
    }

    private void fail(BasiraContext ctx, ProceedingJoinPoint pjp, Audited audited, Throwable t, boolean sensitive) {
        String reason = t instanceof BasiraException be ? be.errorCode().code() : t.getClass().getSimpleName();
        sink.sendAsync(events.build(ctx, ctx.orgId(), audited.action(), audited.objectType(),
                objectId(pjp, audited, null), AuditEvent.Outcome.FAILURE, reason, null, level(sensitive)));
    }

    private static final class CheckedWrapper extends RuntimeException {
        CheckedWrapper(Throwable cause) {
            super(cause);
        }
    }

    private static AuditEvent.Level level(boolean sensitive) {
        return sensitive ? AuditEvent.Level.SENSITIVE : AuditEvent.Level.NORMAL;
    }

    private String objectId(ProceedingJoinPoint pjp, Audited audited, Object result) {
        if (audited.objectId().isEmpty()) {
            return null;
        }
        var method = ((MethodSignature) pjp.getSignature()).getMethod();
        var ec = new MethodBasedEvaluationContext(pjp.getTarget(), method, pjp.getArgs(), names);
        ec.setVariable("result", result);
        try {
            Object v = parser.parseExpression(audited.objectId()).getValue(ec);
            return v == null ? null : String.valueOf(v);
        } catch (org.springframework.expression.EvaluationException e) {
            // 失败路径上没有返回值，引用 #result 的表达式无法求值：审计照常记录，对象 ID 留空，不能掩盖原始异常
            return null;
        }
    }
}
