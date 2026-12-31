package com.basira.iam.permission;

import com.basira.iam.domain.IamErrors;
import com.basira.iam.domain.OrgRoleCode;
import com.basira.iam.domain.PlatformRole;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.event.EventPublisher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 角色模板（安全管理员）和组织自定义角色（组织管理员）的维护。
 *
 * <ul>
 *   <li>模板修改后同步到各组织由它生成的预置角色，不影响自定义角色（《账号权限服务与公共SDK详细设计》1.3）。</li>
 *   <li>模板中去掉的权限点记入 {@code iam_role_template_exclusion}，服务重新注册时不按代码里的预置补回。</li>
 *   <li>模板只能放组织范围（ORG）的权限点；组织管理类权限点（{@code org_grantable=false}）只能放进 ORG_ADMIN 模板。</li>
 *   <li>自定义角色只能从 {@code scope=ORG}、{@code org_grantable=true}、未废弃的权限点中选（SoD-6）；PUBLIC 组织不能建角色（SoD-8）。</li>
 *   <li>任何角色权限变化都递增权限快照版本，各服务据此刷新。</li>
 * </ul>
 */
@Service
public class RoleAdminService {

    private static final Pattern CODE = Pattern.compile("^[A-Z][A-Z0-9_]{1,31}$");
    private static final int MAX_NAME = 64;

    private final JdbcTemplate jdbc;
    private final PermissionRegistry registry;
    private final EventPublisher events;

    public RoleAdminService(JdbcTemplate jdbc, PermissionRegistry registry, EventPublisher events) {
        this.jdbc = jdbc;
        this.registry = registry;
        this.events = events;
    }

    // ---------------------------------------------------------------- 权限点目录

    /** 全部权限点（安全管理员维护模板时选择）。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> permissions() {
        return jdbc.queryForList("""
                SELECT code, service, name, scope, org_grantable, sensitive, deprecated
                FROM iam_permission ORDER BY service, code""");
    }

    /** 组织管理员能放进自定义角色的权限点。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> orgGrantablePermissions() {
        return jdbc.queryForList("""
                SELECT code, service, name, sensitive FROM iam_permission
                WHERE scope = 'ORG' AND org_grantable AND NOT deprecated ORDER BY service, code""");
    }

    // ---------------------------------------------------------------- 角色模板（安全管理员）

    @Transactional(readOnly = true)
    public List<Map<String, Object>> templates() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> t : jdbc.queryForList("SELECT id, code, name, version FROM iam_role_template ORDER BY code")) {
            out.add(withTemplatePermissions(t));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> template(String id) {
        return withTemplatePermissions(requireTemplate(id));
    }

    /**
     * {@code PUT /role-templates/{id}}：{@code {"expected_version", "name"?, "permissions": [...]}}，permissions 为完整列表。
     * 同步到所有由该模板生成的预置角色。
     */
    @Transactional
    public Map<String, Object> updateTemplate(BasiraContext actor, String id, Map<String, Object> body) {
        Map<String, Object> t = jdbc.queryForList("SELECT id, code, name, version FROM iam_role_template WHERE id = ? FOR UPDATE", id)
                .stream().findFirst().orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
        checkVersion(body, ((Number) t.get("version")).intValue());
        String code = (String) t.get("code");
        String name = optionalName(body, (String) t.get("name"));
        Set<String> wanted = permissionList(body, true);
        for (Map<String, Object> p : lookup(wanted)) {
            if (Boolean.TRUE.equals(p.get("deprecated")) || !"ORG".equals(p.get("scope"))) {
                throw new BasiraException(IamErrors.BAD_PERMISSION, Msg.of("iam.permission.template_scope"),
                        Map.of("permission", p.get("code")));
            }
            if (!Boolean.TRUE.equals(p.get("org_grantable")) && !OrgRoleCode.ORG_ADMIN.equals(code)) {
                throw new BasiraException(IamErrors.BAD_PERMISSION, Msg.of("iam.permission.org_admin_only"),
                        Map.of("permission", p.get("code")));
            }
        }
        Set<String> current = new HashSet<>(jdbc.queryForList(
                "SELECT permission_code FROM iam_role_template_permission WHERE template_id = ?", String.class, id));
        List<String> removed = current.stream().filter(c -> !wanted.contains(c)).sorted().toList();
        List<String> added = wanted.stream().filter(c -> !current.contains(c)).sorted().toList();
        for (String c : removed) {
            jdbc.update("DELETE FROM iam_role_template_permission WHERE template_id = ? AND permission_code = ?", id, c);
            jdbc.update("""
                    INSERT INTO iam_role_template_exclusion (template_id, permission_code, excluded_by) VALUES (?, ?, ?)
                    ON CONFLICT (template_id, permission_code) DO UPDATE SET excluded_by = EXCLUDED.excluded_by, excluded_at = now()""",
                    id, c, actor.actorId());
        }
        for (String c : added) {
            jdbc.update("INSERT INTO iam_role_template_permission (template_id, permission_code) VALUES (?, ?)", id, c);
            jdbc.update("DELETE FROM iam_role_template_exclusion WHERE template_id = ? AND permission_code = ?", id, c);
        }
        jdbc.update("UPDATE iam_role_template SET name = ?, version = version + 1 WHERE id = ?", name, id);
        // 同步到各组织的预置角色（名称、权限）；自定义角色不受影响
        List<String> roles = jdbc.queryForList("SELECT id FROM iam_role WHERE template_id = ? AND kind = 'PRESET'", String.class, id);
        for (String roleId : roles) {
            replaceRolePermissions(roleId, wanted);
        }
        jdbc.update("UPDATE iam_role SET name = ?, version = version + 1 WHERE template_id = ? AND kind = 'PRESET'", name, id);
        registry.bumpSnapshot();
        Map<String, Object> ev = new LinkedHashMap<>();
        ev.put("template_id", id);
        ev.put("code", code);
        ev.put("added", added);
        ev.put("removed", removed);
        ev.put("roles_synced", roles.size());
        events.publish("iam.events", id, "iam.role-template.updated", ev);
        Map<String, Object> out = template(id);
        out.put("added", added);
        out.put("removed", removed);
        out.put("roles_synced", roles.size());
        return out;
    }

    // ---------------------------------------------------------------- 组织角色（组织管理员）

    /** 本组织的全部角色（预置、自定义），带权限点列表。 */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> orgRoles(String orgId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "SELECT id, code, name, kind, status, version FROM iam_role WHERE org_id = ? ORDER BY kind, code", orgId)) {
            out.add(withRolePermissions(r));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> orgRole(String orgId, String roleId) {
        return withRolePermissions(requireOrgRole(orgId, roleId, false));
    }

    /** {@code POST /org/roles}：{@code {"code", "name", "permissions": [...]}}。 */
    @Transactional
    public Map<String, Object> createCustom(BasiraContext actor, Map<String, Object> body) {
        String orgId = actor.orgId();
        String type = jdbc.queryForList("SELECT type FROM iam_org WHERE id = ?", String.class, orgId).stream().findFirst().orElse(null);
        if (!"TENANT".equals(type)) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.role.tenant_only"));
        }
        String code = text(body, "code");
        if (code == null || !CODE.matcher(code).matches()) {
            throw new BasiraException(IamErrors.BAD_ROLE, Msg.of("iam.role.code_invalid"), Map.of("field", "code"));
        }
        if (reserved(code)) {
            throw new BasiraException(IamErrors.DUPLICATE_ROLE, Msg.of("iam.role.code_reserved"), Map.of("code", code));
        }
        String name = requiredName(body);
        Set<String> wanted = permissionList(body, false);
        checkCustomPermissions(wanted);
        String roleId = OrgRoleCode.roleId(orgId, code);
        try {
            jdbc.update("""
                    INSERT INTO iam_role (id, org_id, code, name, kind, template_id, status)
                    VALUES (?, ?, ?, ?, 'CUSTOM', NULL, 'ACTIVE')""", roleId, orgId, code, name);
        } catch (DuplicateKeyException e) {
            throw new BasiraException(IamErrors.DUPLICATE_ROLE, Map.of("code", code));
        }
        replaceRolePermissions(roleId, wanted);
        registry.bumpSnapshot();
        events.publish("iam.events", roleId, "iam.role.created", Map.of("role_id", roleId, "org_id", orgId));
        return orgRole(orgId, roleId);
    }

    /**
     * {@code PUT /org/roles/{id}}：{@code {"expected_version", "name"?, "permissions"?, "status"?}}。只能改自定义角色；
     * 停用（DISABLED）后持有它的账号不再有这些权限，也不能再授予。
     */
    @Transactional
    public Map<String, Object> updateCustom(BasiraContext actor, String roleId, Map<String, Object> body) {
        Map<String, Object> r = requireOrgRole(actor.orgId(), roleId, true);
        if (!"CUSTOM".equals(r.get("kind"))) {
            throw new BasiraException(IamErrors.BAD_ROLE, Msg.of("iam.role.custom_only"), Map.of("role", roleId));
        }
        checkVersion(body, ((Number) r.get("version")).intValue());
        String name = optionalName(body, (String) r.get("name"));
        String status = body.get("status") == null ? (String) r.get("status") : body.get("status").toString();
        if (!Set.of("ACTIVE", "DISABLED").contains(status)) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "status"));
        }
        if (body.containsKey("permissions")) {
            Set<String> wanted = permissionList(body, false);
            checkCustomPermissions(wanted);
            replaceRolePermissions(roleId, wanted);
        }
        jdbc.update("UPDATE iam_role SET name = ?, status = ?, version = version + 1 WHERE id = ?", name, status, roleId);
        registry.bumpSnapshot();
        events.publish("iam.events", roleId, "iam.role.updated", Map.of("role_id", roleId, "org_id", actor.orgId(), "status", status));
        return orgRole(actor.orgId(), roleId);
    }

    // ---------------------------------------------------------------- 内部

    private void checkCustomPermissions(Collection<String> codes) {
        for (Map<String, Object> p : lookup(codes)) {
            if (!"ORG".equals(p.get("scope")) || !Boolean.TRUE.equals(p.get("org_grantable")) || Boolean.TRUE.equals(p.get("deprecated"))) {
                throw new BasiraException(IamErrors.BAD_PERMISSION, Map.of("permission", p.get("code")));
            }
        }
    }

    /** 查出给定的权限点；有不存在的直接拒绝。 */
    private List<Map<String, Object>> lookup(Collection<String> codes) {
        if (codes.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT code, scope, org_grantable, deprecated FROM iam_permission WHERE code = ANY (?)",
                (Object) codes.toArray(new String[0]));
        if (rows.size() != codes.size()) {
            Set<String> found = new HashSet<>();
            rows.forEach(x -> found.add((String) x.get("code")));
            String missing = codes.stream().filter(c -> !found.contains(c)).findFirst().orElse("");
            throw new BasiraException(IamErrors.BAD_PERMISSION, Map.of("permission", missing));
        }
        return rows;
    }

    private void replaceRolePermissions(String roleId, Set<String> wanted) {
        jdbc.update("DELETE FROM iam_role_permission WHERE role_id = ? AND NOT (permission_code = ANY (?))",
                roleId, (Object) wanted.toArray(new String[0]));
        for (String c : wanted) {
            jdbc.update("INSERT INTO iam_role_permission (role_id, permission_code) VALUES (?, ?) ON CONFLICT DO NOTHING", roleId, c);
        }
    }

    private boolean reserved(String code) {
        if (OrgRoleCode.PUBLIC_CURATOR.equals(code) || Arrays.stream(PlatformRole.values()).anyMatch(p -> p.name().equals(code))) {
            return true;
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM iam_role_template WHERE code = ?)",
                Boolean.class, code));
    }

    private Map<String, Object> requireTemplate(String id) {
        return jdbc.queryForList("SELECT id, code, name, version FROM iam_role_template WHERE id = ?", id)
                .stream().findFirst().orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
    }

    private Map<String, Object> requireOrgRole(String orgId, String roleId, boolean lock) {
        return jdbc.queryForList("SELECT id, code, name, kind, status, version FROM iam_role WHERE id = ? AND org_id = ?"
                        + (lock ? " FOR UPDATE" : ""), roleId, orgId)
                .stream().findFirst().orElseThrow(() -> new BasiraException(IamErrors.BAD_ROLE, Msg.of("iam.role.not_in_org"),
                        Map.of("role", roleId)));
    }

    private Map<String, Object> withTemplatePermissions(Map<String, Object> t) {
        Map<String, Object> m = new LinkedHashMap<>(t);
        m.put("permissions", jdbc.queryForList("SELECT permission_code FROM iam_role_template_permission WHERE template_id = ? "
                + "ORDER BY permission_code", String.class, t.get("id")));
        m.put("excluded", jdbc.queryForList("SELECT permission_code FROM iam_role_template_exclusion WHERE template_id = ? "
                + "ORDER BY permission_code", String.class, t.get("id")));
        return m;
    }

    private Map<String, Object> withRolePermissions(Map<String, Object> r) {
        Map<String, Object> m = new LinkedHashMap<>(r);
        m.put("permissions", jdbc.queryForList("SELECT permission_code FROM iam_role_permission WHERE role_id = ? ORDER BY permission_code",
                String.class, r.get("id")));
        m.put("holders", jdbc.queryForObject("SELECT count(*) FROM iam_account_role WHERE role_id = ?", Integer.class, r.get("id")));
        return m;
    }

    private static void checkVersion(Map<String, Object> body, int current) {
        Object v = body.get("expected_version");
        if (!(v instanceof Number n)) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "expected_version"));
        }
        if (n.intValue() != current) {
            throw new BasiraException(SdkErrors.VERSION_CONFLICT, Map.of("current_version", current));
        }
    }

    private static Set<String> permissionList(Map<String, Object> body, boolean required) {
        Object v = body.get("permissions");
        if (v == null && !required) {
            return new LinkedHashSet<>();
        }
        if (!(v instanceof List<?> list) || list.stream().anyMatch(x -> !(x instanceof String))) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "permissions"));
        }
        Set<String> out = new LinkedHashSet<>();
        list.forEach(x -> out.add((String) x));
        return out;
    }

    private static String text(Map<String, Object> body, String key) {
        Object v = body.get(key);
        return v == null ? null : v.toString().strip();
    }

    private static String requiredName(Map<String, Object> body) {
        String n = text(body, "name");
        if (n == null || n.isEmpty() || n.length() > MAX_NAME) {
            throw new BasiraException(SdkErrors.VALIDATION, Map.of("field", "name"));
        }
        return n;
    }

    private static String optionalName(Map<String, Object> body, String current) {
        return body.get("name") == null ? current : requiredName(body);
    }
}
