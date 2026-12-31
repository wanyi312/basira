package com.basira.sdk.event;

import java.util.Map;

/** 把 outbox 中的一条记录发到消息队列。生产实现为 Kafka，发送成功（broker 确认）才返回。 */
public interface OutboxSender {

    void send(String topic, String key, Map<String, String> headers, String payload) throws Exception;
}
