package com.basira.ntf.push;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 进程内广播：同步调用所有订阅者。测试中可以让两个 {@link PushHub} 订阅同一个实例，模拟两个服务实例。 */
public class MemoryPushBus implements PushBus {

    private static final Logger log = LoggerFactory.getLogger(MemoryPushBus.class);
    private final List<Consumer<BusMessage>> listeners = new CopyOnWriteArrayList<>();

    @Override
    public void publish(BusMessage message) {
        for (Consumer<BusMessage> l : listeners) {
            try {
                l.accept(message);
            } catch (RuntimeException e) {
                log.warn("Push listener failed", e);
            }
        }
    }

    @Override
    public void subscribe(Consumer<BusMessage> listener) {
        listeners.add(listener);
    }
}
