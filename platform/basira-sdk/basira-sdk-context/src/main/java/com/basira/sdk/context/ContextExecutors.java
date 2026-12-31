package com.basira.sdk.context;

import com.alibaba.ttl.threadpool.TtlExecutors;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;

/** 包装线程池，使提交任务时的上下文传递到执行线程。业务代码中的线程池都必须经过这里包装。 */
public final class ContextExecutors {

    private ContextExecutors() {
    }

    public static Executor wrap(Executor executor) {
        return TtlExecutors.getTtlExecutor(executor);
    }

    public static ExecutorService wrap(ExecutorService executor) {
        return TtlExecutors.getTtlExecutorService(executor);
    }
}
