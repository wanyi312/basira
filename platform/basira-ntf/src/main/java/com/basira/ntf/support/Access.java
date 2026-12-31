package com.basira.ntf.support;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import java.util.Arrays;

/** 少数接口同时对组织用户和平台用户开放（权限点分属两种范围），用它检查“任一权限点”。 */
public final class Access {

    public static final String MESSAGE_READ = "ntf.message:read";
    public static final String PLATFORM_MESSAGE_READ = "ntf.platform-message:read";

    private Access() {
    }

    public static BasiraContext requireAny(String... permissions) {
        BasiraContext ctx = ContextHolder.require();
        if (Arrays.stream(permissions).noneMatch(ctx::hasPermission)) {
            throw new BasiraException(SdkErrors.PERMISSION_DENIED, java.util.Map.of("required", String.join("|", permissions)));
        }
        return ctx;
    }

    /** 读自己的消息、待办、回执。 */
    public static BasiraContext requireMessageRead() {
        return requireAny(MESSAGE_READ, PLATFORM_MESSAGE_READ);
    }
}
