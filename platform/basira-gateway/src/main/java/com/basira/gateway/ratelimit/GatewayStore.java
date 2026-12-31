package com.basira.gateway.ratelimit;

import java.time.Duration;
import reactor.core.publisher.Mono;

/** 网关在多个实例之间共享的状态：会话吊销名单和限流令牌桶。生产使用 Redis。 */
public interface GatewayStore {

    /** 会话是否已被吊销（账号权限服务写入 {@code iam:revoked-sid:<sid>}）。存储不可用时返回错误，调用方据此拒绝请求。 */
    Mono<Boolean> isRevoked(String sessionId);

    /**
     * 从令牌桶取一个令牌。
     *
     * @param capacity 桶容量（允许的突发数）
     * @param refill   每产生一个令牌需要的时间
     */
    Mono<Acquire> acquire(String key, int capacity, Duration refill);

    /** @param waitMillis 未取到时，下一个令牌产生前需要等待的毫秒数 */
    record Acquire(boolean allowed, long waitMillis) {
    }
}
