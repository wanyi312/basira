package com.basira.ntf.recipient;

import com.basira.sdk.iamclient.IamClient;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 通过账号权限服务查询账号（只返回状态正常的账号）。按“组织 + 角色”的查询缓存 60 秒，
 * 角色、账号状态变化时由事件清除（{@link #evictAll}）。按 ID 的查询不缓存：用于校验收件人和生成水印，要求实时。
 */
@Component
public class Directory {

    private static final Duration TTL = Duration.ofSeconds(60);

    private record Cached(List<IamClient.AccountInfo> accounts, Instant at) {
    }

    private final IamClient iam;
    private final ServiceTokenProvider tokens;
    private final Clock clock;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public Directory(IamClient iam, ServiceTokenProvider tokens, Clock clock) {
        this.iam = iam;
        this.tokens = tokens;
        this.clock = clock;
    }

    public List<IamClient.AccountInfo> inRole(String orgId, String roleCode) {
        String key = orgId + "|" + (roleCode == null ? "*" : roleCode);
        Cached c = cache.get(key);
        Instant now = clock.instant();
        if (c != null && now.isBefore(c.at().plus(TTL))) {
            return c.accounts();
        }
        List<IamClient.AccountInfo> fresh = List.copyOf(tokens.call(t -> iam.accounts(orgId, roleCode, t)));
        cache.put(key, new Cached(fresh, now));
        return fresh;
    }

    public List<IamClient.AccountInfo> byIds(Collection<String> ids) {
        return ids.isEmpty() ? List.of() : tokens.call(t -> iam.accountsByIds(ids, t));
    }

    public List<IamClient.AccountInfo> byId(String id) {
        return byIds(List.of(id));
    }

    public List<IamClient.OrgInfo> orgs() {
        return tokens.call(iam::orgs);
    }

    public void evictAll() {
        cache.clear();
    }
}
