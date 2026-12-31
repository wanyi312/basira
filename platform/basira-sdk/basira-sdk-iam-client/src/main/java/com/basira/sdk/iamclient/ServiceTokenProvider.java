package com.basira.sdk.iamclient;

import java.time.Clock;
import java.time.Duration;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 本服务的服务令牌：缓存、到期前续期、调用失败时重试。
 *
 * <ul>
 *   <li>到期前 2 分钟续期（服务令牌有效期 10 分钟）。</li>
 *   <li>续期失败但旧令牌还有至少 10 秒有效期时继续使用旧令牌，避免账号权限服务短暂不可用时所有服务间调用同时失败。</li>
 *   <li>{@link #call} 遇到 401（如签名密钥轮换后旧令牌失效）时作废缓存，换新令牌重试一次。</li>
 * </ul>
 */
public final class ServiceTokenProvider implements Supplier<String> {

    private static final Logger log = LoggerFactory.getLogger(ServiceTokenProvider.class);
    private static final Duration RENEW_BEFORE = Duration.ofMinutes(2);
    private static final Duration MIN_REMAINING = Duration.ofSeconds(10);

    private final Supplier<IamClient.ServiceToken> fetcher;
    private final Clock clock;
    private volatile IamClient.ServiceToken current;

    public ServiceTokenProvider(Supplier<IamClient.ServiceToken> fetcher, Clock clock) {
        this.fetcher = fetcher;
        this.clock = clock;
    }

    public static ServiceTokenProvider of(IamClient client, String clientId, String clientSecret, Clock clock) {
        return new ServiceTokenProvider(() -> client.fetchServiceToken(clientId, clientSecret), clock);
    }

    @Override
    public String get() {
        IamClient.ServiceToken t = current;
        if (t != null && clock.instant().isBefore(t.expiresAt().minus(RENEW_BEFORE))) {
            return t.token();
        }
        return renew(t);
    }

    private synchronized String renew(IamClient.ServiceToken seen) {
        IamClient.ServiceToken t = current;
        if (t != seen && t != null && clock.instant().isBefore(t.expiresAt().minus(RENEW_BEFORE))) {
            return t.token(); // 其他线程刚刚续期
        }
        try {
            current = fetcher.get();
            return current.token();
        } catch (RuntimeException e) {
            if (t != null && clock.instant().isBefore(t.expiresAt().minus(MIN_REMAINING))) {
                log.warn("Service token renewal failed, using the current token until it expires: {}", e.toString());
                return t.token();
            }
            throw e;
        }
    }

    public void invalidate() {
        current = null;
    }

    /** 带服务令牌调用；401 时换新令牌重试一次。 */
    public <T> T call(Function<String, T> fn) {
        try {
            return fn.apply(get());
        } catch (IamClientException e) {
            if (!e.isUnauthorized()) {
                throw e;
            }
            invalidate();
            return fn.apply(get());
        }
    }
}
