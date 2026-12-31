package com.basira.sdk.data;

import java.util.function.Supplier;

/** 当前线程是否处于 {@link CrossOrgAccess} 方法内。只能由 {@link CrossOrgAccessAspect} 打开。 */
public final class OrgBypass {

    private static final ThreadLocal<Integer> DEPTH = ThreadLocal.withInitial(() -> 0);

    private OrgBypass() {
    }

    public static boolean active() {
        return DEPTH.get() > 0;
    }

    static <T> T call(Supplier<T> action) {
        DEPTH.set(DEPTH.get() + 1);
        try {
            return action.get();
        } finally {
            int d = DEPTH.get() - 1;
            if (d == 0) {
                DEPTH.remove();
            } else {
                DEPTH.set(d);
            }
        }
    }
}
