package com.basira.iam.permission;

import com.basira.iam.domain.OrgRoleCode;
import com.basira.iam.domain.PlatformRole;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.security.PermissionDeclaration;
import com.basira.sdk.security.PermissionSnapshot;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 权限点目录与“角色 → 权限点”快照。
 * <ul>
 *   <li>各服务启动时注册本服务的权限点；不再声明的旧权限点标记为废弃（不删除，历史授权可追溯）。</li>
 *   <li>preset 中的平台角色、公共数据管理员直接授予；组织角色写入角色模板，并同步到由该模板生成的预置角色。</li>
 *   <li>任何变化都使快照版本 +1 并发出 {@code iam.permission.snapshot-changed}。</li>
 * </ul>
 */
@Service
public class PermissionRegistry {

    private final JdbcTemplate jdbc;
    private final EventPublisher events;

    public PermissionRegistry(JdbcTemplate jdbc, EventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    @Transactional
    public long register(String service, List<PermissionDeclaration> declarations) {
        // 同一服务多实例同时启动时串行化
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext('iam.permission.register'))", Object.class);
        int changed = 0;
        Set<String> codes = new HashSet<>();
        for (PermissionDeclaration d : declarations) {
            if (!d.code().startsWith(prefixOf(service))) {
                throw new IllegalArgumentException("Permission " + d.code() + " does not belong to service " + service);
            }
            codes.add(d.code());
            changed += jdbc.update("""
                    INSERT INTO iam_permission (code, service, name, scope, org_grantable, sensitive, deprecated)
                    VALUES (?, ?, ?, ?, ?, ?, FALSE)
                    ON CONFLICT (code) DO UPDATE SET name = EXCLUDED.name, scope = EXCLUDED.scope,
                      org_grantable = EXCLUDED.org_grantable, sensitive = EXCLUDED.sensitive, deprecated = FALSE
                    WHERE (iam_permission.name, iam_permission.scope, iam_permission.org_grantable,
                           iam_permission.sensitive, iam_permission.deprecated, iam_permission.service)
                      IS DISTINCT FROM (EXCLUDED.name, EXCLUDED.scope, EXCLUDED.org_grantable, EXCLUDED.sensitive,
                           FALSE, EXCLUDED.service)""",
                    d.code(), service, d.name(), d.scope(), d.orgGrantable(), d.sensitive());
            for (String role : d.presetRoles()) {
                changed += grantPreset(role, d);
            }
        }
        List<String> stale = jdbc.queryForList("SELECT code FROM iam_permission WHERE service = ? AND NOT deprecated",
                String.class, service);
        for (String code : stale) {
            if (!codes.contains(code)) {
                changed += jdbc.update("UPDATE iam_permission SET deprecated = TRUE WHERE code = ?", code);
            }
        }
        return changed > 0 ? bumpSnapshot() : currentVersion();
    }

    private int grantPreset(String role, PermissionDeclaration d) {
        if (PlatformRole.fromCode(role).isPresent()) {
            if (!"PLATFORM".equals(d.scope())) {
                throw new IllegalArgumentException(d.code() + ": ORG permissions cannot be preset to platform role " + role);
            }
            return jdbc.update("INSERT INTO iam_role_permission VALUES (?, ?) ON CONFLICT DO NOTHING",
                    PlatformRole.valueOf(role).roleId(), d.code());
        }
        if (!"ORG".equals(d.scope())) {
            throw new IllegalArgumentException(d.code() + ": PLATFORM permissions cannot be preset to org role " + role);
        }
        if (OrgRoleCode.PUBLIC_CURATOR.equals(role)) {
            return jdbc.update("INSERT INTO iam_role_permission VALUES (?, ?) ON CONFLICT DO NOTHING",
                    OrgRoleCode.PUBLIC_CURATOR_ROLE_ID, d.code());
        }
        // 安全管理员从模板中去掉过的不再补回（iam_role_template_exclusion）
        int n = jdbc.update("""
                INSERT INTO iam_role_template_permission (template_id, permission_code)
                SELECT t.id, ? FROM iam_role_template t WHERE t.code = ?
                  AND NOT EXISTS (SELECT 1 FROM iam_role_template_exclusion x WHERE x.template_id = t.id AND x.permission_code = ?)
                ON CONFLICT DO NOTHING""", d.code(), role, d.code());
        if (n == 0 && !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM iam_role_template WHERE code = ?)", Boolean.class, role))) {
            throw new IllegalArgumentException(d.code() + ": unknown preset role " + role);
        }
        return n + jdbc.update("""
                INSERT INTO iam_role_permission (role_id, permission_code)
                SELECT r.id, ? FROM iam_role r JOIN iam_role_template t ON t.id = r.template_id
                WHERE t.code = ? AND r.kind = 'PRESET'
                  AND NOT EXISTS (SELECT 1 FROM iam_role_template_exclusion x WHERE x.template_id = t.id AND x.permission_code = ?)
                ON CONFLICT DO NOTHING""", d.code(), role, d.code());
    }

    public long currentVersion() {
        return jdbc.queryForObject("SELECT version FROM iam_snapshot_version WHERE id = 1", Long.class);
    }

    /** 角色权限发生任何变化后调用。 */
    @Transactional
    public long bumpSnapshot() {
        long v = jdbc.queryForObject("UPDATE iam_snapshot_version SET version = version + 1 WHERE id = 1 RETURNING version",
                Long.class);
        events.publish("iam.events", "snapshot", "iam.permission.snapshot-changed", Map.of("version", v));
        return v;
    }

    /** @return 版本高于 sinceVersion 时返回完整快照，否则返回 null（调用方保持本地快照） */
    @Transactional(readOnly = true)
    public PermissionSnapshot snapshotSince(long sinceVersion) {
        long v = currentVersion();
        if (v <= sinceVersion) {
            return null;
        }
        Map<String, Set<String>> map = new HashMap<>();
        jdbc.query("""
                SELECT rp.role_id, rp.permission_code FROM iam_role_permission rp
                JOIN iam_role r ON r.id = rp.role_id AND r.status = 'ACTIVE'
                JOIN iam_permission p ON p.code = rp.permission_code AND NOT p.deprecated""",
                rs -> {
                    map.computeIfAbsent(rs.getString(1), k -> new HashSet<>()).add(rs.getString(2));
                });
        return new PermissionSnapshot(v, map);
    }

    /** 服务名到权限点前缀，与 SDK 客户端使用同一条规则。 */
    static String prefixOf(String service) {
        return com.basira.sdk.iamclient.PermissionRegistrar.prefixOf(service);
    }
}
