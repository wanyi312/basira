package com.basira.sdk.iamclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 处理 {@code iam.events} 主题中与本地缓存有关的事件。每个服务实例都要收到全部事件（广播），
 * 所以这些消息不走 {@code IdempotentConsumer}；重复处理只是多清一次缓存，没有副作用。
 */
public final class IamEventHandler {

    private static final Logger log = LoggerFactory.getLogger(IamEventHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final String TOPIC = "iam.events";

    private final RemoteAuthzVersionChecker authz;
    private final PermissionSnapshotRefresher snapshots;

    /** 两个参数都可以为 null（对应的缓存不存在时，相关事件被忽略）。 */
    public IamEventHandler(RemoteAuthzVersionChecker authz, PermissionSnapshotRefresher snapshots) {
        this.authz = authz;
        this.snapshots = snapshots;
    }

    /** @param envelopeJson 统一事件结构的 JSON */
    public void handle(String envelopeJson) {
        JsonNode e;
        try {
            e = JSON.readTree(envelopeJson);
        } catch (Exception ex) {
            log.warn("Ignoring malformed IAM event: {}", ex.toString());
            return;
        }
        switch (e.path("type").asText()) {
            case "iam.account.authz-changed", "iam.account.disabled" -> {
                String account = e.path("data").path("account_id").asText(null);
                if (account != null && authz != null) {
                    authz.evict(account);
                }
            }
            case "iam.permission.snapshot-changed" -> {
                if (snapshots != null) {
                    snapshots.refreshNow();
                }
            }
            default -> {
                // 其他 IAM 事件与本地缓存无关
            }
        }
    }
}
