package com.basira.iam.org;

import com.basira.iam.domain.IamErrors;
import com.basira.iam.domain.OrgRoleCode;
import com.basira.iam.permission.PermissionRegistry;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 组织开通、停用。开通时按角色模板生成预置角色（ORG_ADMIN / REVIEWER / MEMBER）。 */
@Service
public class OrgService {

    public record Org(String id, String type, String name, String status) {
    }

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final PermissionRegistry permissions;

    public OrgService(JdbcTemplate jdbc, EventPublisher events, PermissionRegistry permissions) {
        this.jdbc = jdbc;
        this.events = events;
        this.permissions = permissions;
    }

    @Transactional
    public Org create(String name, String actorId) {
        String id = Ids.next("ORG");
        try {
            jdbc.update("INSERT INTO iam_org (id, type, name, status, created_by) VALUES (?, 'TENANT', ?, 'ACTIVE', ?)",
                    id, name.trim(), actorId);
        } catch (DuplicateKeyException e) {
            throw new BasiraException(IamErrors.DUPLICATE_ORG_NAME);
        }
        for (Map<String, Object> t : jdbc.queryForList("SELECT id, code, name FROM iam_role_template ORDER BY code")) {
            String roleId = OrgRoleCode.roleId(id, (String) t.get("code"));
            jdbc.update("""
                    INSERT INTO iam_role (id, org_id, code, name, kind, template_id, status)
                    VALUES (?, ?, ?, ?, 'PRESET', ?, 'ACTIVE')""", roleId, id, t.get("code"), t.get("name"), t.get("id"));
            jdbc.update("""
                    INSERT INTO iam_role_permission (role_id, permission_code)
                    SELECT ?, permission_code FROM iam_role_template_permission WHERE template_id = ?""",
                    roleId, t.get("id"));
        }
        permissions.bumpSnapshot();
        events.publish("iam.events", id, "iam.org.created", Map.of("org_id", id, "name", name.trim()));
        return get(id);
    }

    @Transactional
    public Org disable(String orgId, List<String> revokeSessionsOf, java.util.function.Consumer<String> revoker) {
        Org org = get(orgId);
        if (!"TENANT".equals(org.type()) || !"ACTIVE".equals(org.status())) {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
        jdbc.update("UPDATE iam_org SET status = 'DISABLED', updated_at = now(), version = version + 1 WHERE id = ?", orgId);
        revokeSessionsOf.forEach(revoker);
        events.publish("iam.events", orgId, "iam.org.disabled", Map.of("org_id", orgId));
        return get(orgId);
    }

    /** 归档：只能归档已停用的业务组织，不可恢复。 */
    @Transactional
    public Org archive(String orgId) {
        Org org = get(orgId);
        if (!"TENANT".equals(org.type()) || !"DISABLED".equals(org.status())) {
            throw new BasiraException(IamErrors.BAD_STATE, com.basira.sdk.core.error.Msg.of("iam.org.archive_requires_disabled"));
        }
        jdbc.update("""
                UPDATE iam_org SET status = 'ARCHIVED', archived_at = now(), updated_at = now(), version = version + 1
                WHERE id = ?""", orgId);
        events.publish("iam.events", orgId, "iam.org.archived", Map.of("org_id", orgId));
        return get(orgId);
    }

    public Org get(String id) {
        return jdbc.query("SELECT id, type, name, status FROM iam_org WHERE id = ?", new DataClassRowMapper<>(Org.class), id)
                .stream().findFirst().orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
    }

    public List<Org> list() {
        return jdbc.query("SELECT id, type, name, status FROM iam_org WHERE type = 'TENANT' ORDER BY status = 'ARCHIVED', name",
                new DataClassRowMapper<>(Org.class));
    }
}
