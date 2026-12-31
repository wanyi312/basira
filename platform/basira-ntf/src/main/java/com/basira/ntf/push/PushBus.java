package com.basira.ntf.push;

import java.util.function.Consumer;

/** 实例之间的广播通道。生产使用 Redis 发布订阅；单实例开发、测试使用内存实现。 */
public interface PushBus {

    void publish(BusMessage message);

    void subscribe(Consumer<BusMessage> listener);
}
