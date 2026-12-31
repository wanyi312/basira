package com.basira.source.adapter;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 流式信源的一次连接（《信源服务详细设计》2.1 STREAM）。连接断开（对方关闭、网络错误）时 {@link #closed()} 完成：
 * 正常关闭正常完成，出错时异常完成。采集框架负责重连（指数退避）、长时间没有消息时主动断开重连。
 */
public interface StreamSession extends AutoCloseable {

    CompletableFuture<Void> closed();

    /** 写入健康状态详情，如订阅的范围。 */
    default Map<String, Object> detail() {
        return Map.of();
    }

    /** 主动关闭（停用信源、失去租约、停机）。可以重复调用。 */
    @Override
    void close();
}
