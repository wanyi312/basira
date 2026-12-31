package com.basira.gateway.ratelimit;

import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import reactor.core.publisher.Mono;

/** Redis 实现。令牌桶在一个 Lua 脚本中原子地完成，时间取 Redis 服务器时间，避免各网关实例时钟不一致。 */
public class RedisGatewayStore implements GatewayStore {

    @SuppressWarnings("rawtypes")
    private static final RedisScript<List> BUCKET = RedisScript.of("""
            local capacity = tonumber(ARGV[1])
            local refill = tonumber(ARGV[2])
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local data = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local ts = tonumber(data[2])
            if tokens == nil or ts == nil then
              tokens = capacity
              ts = now
            end
            tokens = math.min(capacity, tokens + math.max(0, now - ts) / refill)
            local allowed = 0
            local wait = 0
            if tokens >= 1 then
              tokens = tokens - 1
              allowed = 1
            else
              wait = math.ceil((1 - tokens) * refill)
            end
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
            redis.call('PEXPIRE', KEYS[1], math.ceil(capacity * refill) + 1000)
            return {allowed, wait}
            """, List.class);

    private final ReactiveStringRedisTemplate redis;

    public RedisGatewayStore(ReactiveStringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public Mono<Boolean> isRevoked(String sessionId) {
        return redis.hasKey("iam:revoked-sid:" + sessionId);
    }

    @Override
    public Mono<Acquire> acquire(String key, int capacity, Duration refill) {
        return redis.execute(BUCKET, List.of("gw:rl:" + key),
                        List.of(Integer.toString(capacity), Long.toString(Math.max(1, refill.toMillis()))))
                .next()
                .map(r -> new Acquire(((Number) r.get(0)).longValue() == 1, ((Number) r.get(1)).longValue()));
    }
}
