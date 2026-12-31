package com.basira.biz.support;

import com.basira.sdk.context.Orgs;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 已停用的组织。停用后不再融合该组织的素材、不再向它分发公共素材、不再执行它的航迹规则（已有数据保留，只读）。
 * 各实例缓存停用名单：收到 {@code iam.org.disabled} 的实例立即生效，其他实例最迟 {@code refresh} 后生效。
 */
public class OrgStatus {

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Duration refresh;
    private volatile Set<String> disabled;
    private volatile Instant loadedAt = Instant.EPOCH;

    public OrgStatus(JdbcTemplate jdbc, Clock clock, Duration refresh) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.refresh = refresh;
    }

    public boolean isDisabled(String orgId) {
        if (orgId == null || Orgs.isReserved(orgId)) {
            return false;
        }
        return current().contains(orgId);
    }

    /** 记录停用（重复的事件不改变停用时间）。 */
    public void disable(String orgId) {
        jdbc.update("INSERT INTO biz_disabled_org (org_id, disabled_at) VALUES (?, ?) ON CONFLICT (org_id) DO NOTHING",
                orgId, Sql.ts(clock.instant()));
        loadedAt = Instant.EPOCH;
    }

    private Set<String> current() {
        Set<String> s = disabled;
        if (s == null || loadedAt.plus(refresh).isBefore(clock.instant())) {
            s = new HashSet<>(jdbc.queryForList("SELECT org_id FROM biz_disabled_org", String.class));
            disabled = s;
            loadedAt = clock.instant();
        }
        return s;
    }
}
