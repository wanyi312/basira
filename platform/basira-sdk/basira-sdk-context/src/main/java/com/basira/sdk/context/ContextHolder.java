package com.basira.sdk.context;

import com.alibaba.ttl.TransmittableThreadLocal;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 当前线程的请求上下文。使用 TransmittableThreadLocal，配合 {@link ContextExecutors} 包装的线程池时，上下文会传递给子任务。
 * 取不到上下文时 {@link #require()} 直接抛异常：任何依赖上下文的逻辑都必须 fail closed。
 */
public final class ContextHolder {

    private static final TransmittableThreadLocal<BasiraContext> CURRENT = new TransmittableThreadLocal<>();

    private ContextHolder() {
    }

    public static Optional<BasiraContext> current() {
        return Optional.ofNullable(CURRENT.get());
    }

    public static BasiraContext require() {
        BasiraContext ctx = CURRENT.get();
        if (ctx == null) {
            throw new BasiraException(SdkErrors.NO_ORG_CONTEXT);
        }
        return ctx;
    }

    public static void set(BasiraContext ctx) {
        CURRENT.set(ctx);
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** 在给定上下文中执行，结束后恢复原来的上下文（可以嵌套）。 */
    public static <T> T callWith(BasiraContext ctx, Supplier<T> action) {
        BasiraContext previous = CURRENT.get();
        CURRENT.set(ctx);
        try {
            return action.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    public static void runWith(BasiraContext ctx, Runnable action) {
        callWith(ctx, () -> {
            action.run();
            return null;
        });
    }
}
