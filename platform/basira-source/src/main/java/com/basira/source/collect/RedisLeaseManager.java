package com.basira.source.collect;

import java.time.Duration;
import java.util.List;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/** Redis 租约：键 {@code src:lease:<信源ID>}，值为实例标识。取得、续约、释放都用脚本保证原子性。 */
public class RedisLeaseManager implements LeaseManager {

    private static final DefaultRedisScript<Long> ACQUIRE = new DefaultRedisScript<>("""
            local cur = redis.call('GET', KEYS[1])
            if cur == false or cur == ARGV[1] then
              redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
              return 1
            end
            return 0""", Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0""", Long.class);

    private final StringRedisTemplate redis;

    public RedisLeaseManager(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    public boolean acquire(String sourceId, String worker, Duration ttl) {
        Long r = redis.execute(ACQUIRE, List.of(key(sourceId)), worker, String.valueOf(ttl.toMillis()));
        return r != null && r == 1;
    }

    @Override
    public void release(String sourceId, String worker) {
        redis.execute(RELEASE, List.of(key(sourceId)), worker);
    }

    private static String key(String sourceId) {
        return "src:lease:" + sourceId;
    }
}
