package com.basira.iam.config;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.id.Ids;
import java.util.Set;
import java.util.function.Supplier;

/** 没有请求令牌的场景（启动任务、定时任务、登录类公开接口）以本服务身份运行，事件和审计据此记录来源。 */
public final class SystemContext {

    public static final String SERVICE = "basira-iam";

    private SystemContext() {
    }

    public static BasiraContext create(String traceId) {
        return BasiraContext.service(SERVICE, "PLATFORM", Set.of(), traceId == null ? Ids.ulid() : traceId);
    }

    public static void run(Runnable r) {
        ContextHolder.runWith(create(null), r);
    }

    public static <T> T call(Supplier<T> s) {
        return ContextHolder.callWith(create(null), s);
    }
}
