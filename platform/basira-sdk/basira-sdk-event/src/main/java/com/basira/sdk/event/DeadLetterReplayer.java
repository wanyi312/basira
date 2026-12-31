package com.basira.sdk.event;

import java.util.Map;

/**
 * 重放一条死信：交给本服务原来的消息处理逻辑重新处理一次（在本服务内执行，不重新发到原主题，订阅同一主题的其他服务不受影响）。
 * 服务提供这个 Bean 后，SDK 才启用死信接口。处理失败抛异常。
 */
@FunctionalInterface
public interface DeadLetterReplayer {

    void replay(String originalTopic, Map<String, String> headers, String payload);
}
