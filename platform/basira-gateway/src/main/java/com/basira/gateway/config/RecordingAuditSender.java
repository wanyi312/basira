package com.basira.gateway.config;

import com.basira.gateway.audit.GatewayAudit;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/** 只用于测试：把审计事件保存在内存中。 */
public class RecordingAuditSender implements GatewayAudit.Sender {

    private final List<String> events = new CopyOnWriteArrayList<>();

    @Override
    public void send(String key, String payload, Consumer<Throwable> onFailure) {
        events.add(payload);
    }

    public List<String> events() {
        return events;
    }
}
