package com.basira.sdk.web;

import java.time.Duration;
import java.util.Optional;

/** 写请求幂等记录的存储，生产实现为 Redis（{@code SET NX EX}）。 */
public interface IdempotencyStore {

    record StoredResponse(int status, String contentType, byte[] body) {
    }

    /** 占用键。返回 false 表示键已存在（处理中或已完成）。 */
    boolean tryStart(String key, Duration ttl);

    /** @return 已完成请求的响应；处理中时为空 */
    Optional<StoredResponse> completed(String key);

    void complete(String key, StoredResponse response, Duration ttl);

    /** 处理失败（5xx）时释放键，允许重试。 */
    void release(String key);
}
