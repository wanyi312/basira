package com.basira.ntf.push;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

/**
 * 实例之间广播的推送指令。每个实例只处理自己持有的连接。
 *
 * @param kind PUSH：推给指定账号；TOPIC：推给某组织中订阅了某主题的连接；CLOSE_SESSION：关闭某会话的全部连接；
 *             EVICT_DIRECTORY：清除收件人缓存
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record BusMessage(String kind, List<Target> pushes, String orgId, String topic, Map<String, Object> payload,
                         String sessionId, String reason) {

    public record Target(String accountId, Map<String, Object> payload) {
    }

    public static BusMessage push(List<Target> pushes) {
        return new BusMessage("PUSH", pushes, null, null, null, null, null);
    }

    public static BusMessage topic(String orgId, String topic, Map<String, Object> payload) {
        return new BusMessage("TOPIC", null, orgId, topic, payload, null, null);
    }

    public static BusMessage closeSession(String sessionId, String reason) {
        return new BusMessage("CLOSE_SESSION", null, null, null, null, sessionId, reason);
    }

    public static BusMessage evictDirectory() {
        return new BusMessage("EVICT_DIRECTORY", null, null, null, null, null, null);
    }
}
