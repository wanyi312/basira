package com.basira.iam.config;

import com.basira.sdk.security.AuthzVersionChecker;
import com.basira.sdk.security.PermissionResolver;
import com.basira.sdk.security.SessionRevocationChecker;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;

/**
 * 账号权限服务自身的令牌校验直接查本地库（其他服务用 Redis 黑名单和权限快照）。
 * 管理接口调用量小，不做缓存，授权变化立即生效。
 */
@Configuration(proxyBeanMethods = false)
public class LocalAuthorizationConfig {

    @Bean
    SessionRevocationChecker localSessionRevocationChecker(JdbcTemplate jdbc) {
        return sid -> {
            List<Boolean> r = jdbc.queryForList(
                    "SELECT revoked_at IS NOT NULL OR expires_at < now() FROM iam_session WHERE id = ?", Boolean.class, sid);
            return r.isEmpty() || r.get(0);
        };
    }

    @Bean
    AuthzVersionChecker localAuthzVersionChecker(JdbcTemplate jdbc) {
        return accountId -> {
            if (accountId.startsWith("svc:")) {
                return 0;
            }
            List<Integer> r = jdbc.queryForList(
                    "SELECT authz_version FROM iam_account WHERE id = ? AND status <> 'DISABLED'", Integer.class, accountId);
            return r.isEmpty() ? -1 : r.get(0);
        };
    }

    @Bean
    PermissionResolver localPermissionResolver(NamedParameterJdbcTemplate jdbc) {
        return (Collection<String> roleIds) -> {
            if (roleIds.isEmpty()) {
                return Set.of();
            }
            return new TreeSet<>(jdbc.queryForList("""
                    SELECT rp.permission_code FROM iam_role_permission rp
                    JOIN iam_role r ON r.id = rp.role_id AND r.status = 'ACTIVE'
                    JOIN iam_permission p ON p.code = rp.permission_code AND NOT p.deprecated
                    WHERE rp.role_id IN (:roles)""", java.util.Map.of("roles", roleIds), String.class));
        };
    }
}
