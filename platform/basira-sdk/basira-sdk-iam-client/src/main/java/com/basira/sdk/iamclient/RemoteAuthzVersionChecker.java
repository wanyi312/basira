package com.basira.sdk.iamclient;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.security.AuthzVersionChecker;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 远程查询账号的授权版本，带缓存。
 *
 * <ul>
 *   <li>缓存 60 秒；收到 {@code iam.account.authz-changed} 事件时立即清除该账号的缓存（{@link #evict}）。</li>
 *   <li>账号权限服务不可用时，5 分钟内的缓存继续使用；没有缓存时拒绝请求（返回 503），不放行。</li>
 *   <li>账号已停用或不存在时返回 -1，令牌立即失效。</li>
 * </ul>
 */
public final class RemoteAuthzVersionChecker implements AuthzVersionChecker {

    private static final Logger log = LoggerFactory.getLogger(RemoteAuthzVersionChecker.class);
    private static final int MAX_ENTRIES = 100_000;

    private record Entry(int version, Instant fetchedAt) {
    }

    private final IamClient client;
    private final ServiceTokenProvider tokens;
    private final Clock clock;
    private final Duration ttl;
    private final Duration staleGrace;
    private final Map<String, Entry> cache = new ConcurrentHashMap<>();

    public RemoteAuthzVersionChecker(IamClient client, ServiceTokenProvider tokens, Clock clock, Duration ttl,
                                     Duration staleGrace) {
        this.client = client;
        this.tokens = tokens;
        this.clock = clock;
        this.ttl = ttl;
        this.staleGrace = staleGrace;
    }

    @Override
    public int currentVersion(String accountId) {
        Instant now = clock.instant();
        Entry e = cache.get(accountId);
        if (e != null && now.isBefore(e.fetchedAt().plus(ttl))) {
            return e.version();
        }
        try {
            IamClient.AuthzState s = tokens.call(t -> client.authz(accountId, t));
            int v = "DISABLED".equals(s.status()) || "NOT_FOUND".equals(s.status()) ? -1 : s.authzVersion();
            if (cache.size() >= MAX_ENTRIES) {
                cache.clear();
            }
            cache.put(accountId, new Entry(v, now));
            return v;
        } catch (IamClientException ex) {
            if (e != null && now.isBefore(e.fetchedAt().plus(staleGrace))) {
                log.warn("IAM unavailable, using cached authz version for {}: {}", accountId, ex.getMessage());
                return e.version();
            }
            throw new BasiraException(SdkErrors.IAM_UNAVAILABLE, Map.of("account", accountId, "cause", ex.getMessage()));
        }
    }

    public void evict(String accountId) {
        cache.remove(accountId);
    }

    public void evictAll() {
        cache.clear();
    }
}
