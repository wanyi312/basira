package com.basira.iam.account;

import com.basira.iam.auth.MfaService;
import com.basira.iam.auth.SessionService;
import com.basira.iam.domain.IamErrors;
import com.basira.iam.domain.OrgRoleCode;
import com.basira.iam.domain.PlatformRole;
import com.basira.iam.org.OrgService;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.crypto.PasswordHasher;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 账号与授权管理，包含职责分离（SoD）规则：
 * <ol>
 *   <li>SoD-1 账号只能持有本组织的角色（数据库复合外键兜底）。</li>
 *   <li>SoD-2 平台账号只能持有一种三员角色，且不能持有业务角色（唯一索引 + 本类检查）。</li>
 *   <li>SoD-3 不能给自己授权、停用自己（数据库 CHECK 兜底）。</li>
 *   <li>SoD-4 系统管理员建账号，安全管理员授予平台角色和组织管理员：创建和授权由不同的人完成。</li>
 *   <li>SoD-5 组织管理员只能管理本组织，且不能授予组织管理员角色。</li>
 *   <li>SoD-8 PUBLIC 组织的账号只能持有公共数据管理员角色，由安全管理员授予；三员不能兼任（复合外键兜底）。</li>
 *   <li>每种三员角色至少保留一个可用账号。</li>
 * </ol>
 */
@Service
public class AccountAdminService {

    public record Created(String accountId, String employeeNo, String initialPassword) {
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;
    private final AccountRepository accounts;
    private final PasswordHasher hasher;
    private final OrgService orgs;
    private final SessionService sessions;
    private final MfaService mfa;
    private final EventPublisher events;
    private final Clock clock;

    public AccountAdminService(JdbcTemplate jdbc, AccountRepository accounts, PasswordHasher hasher, OrgService orgs,
                               SessionService sessions, MfaService mfa, EventPublisher events,
                               Clock clock) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.hasher = hasher;
        this.orgs = orgs;
        this.sessions = sessions;
        this.mfa = mfa;
        this.events = events;
        this.clock = clock;
    }

    /** 创建账号，返回一次性初始密码（首次登录强制修改）。 */
    @Transactional
    public Created create(String orgId, String employeeNo, String displayName, boolean mfaRequired, String actorId) {
        OrgService.Org org = orgs.get(orgId);
        if (!"ACTIVE".equals(org.status())) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.org.unavailable"));
        }
        String no = employeeNo == null ? "" : employeeNo.trim();
        if (!no.matches("[A-Za-z0-9_-]{2,32}")) {
            throw new BasiraException(com.basira.sdk.core.error.SdkErrors.VALIDATION, Msg.of("iam.account.bad_employee_no"));
        }
        String id = Ids.next("ACC");
        String initial = initialPassword();
        String hash = hasher.hash(initial);
        try {
            jdbc.update("""
                    INSERT INTO iam_account (id, org_id, employee_no, display_name, account_type, status, password_hash,
                      password_changed_at, must_change_password, mfa_required, created_by)
                    VALUES (?, ?, ?, ?, ?, 'ACTIVE', ?, ?, TRUE, ?, ?)""",
                    id, orgId, no, displayName, "PLATFORM".equals(orgId) ? "PLATFORM" : "ORG", hash,
                    Timestamp.from(clock.instant()), mfaRequired || !"TENANT".equals(org.type()), actorId);
        } catch (DuplicateKeyException e) {
            throw new BasiraException(IamErrors.DUPLICATE_EMPLOYEE_NO);
        }
        jdbc.update("INSERT INTO iam_password_history (account_id, password_hash) VALUES (?, ?)", id, hash);
        events.publish("iam.events", id, "iam.account.created", Map.of("account_id", id, "org_id", orgId));
        return new Created(id, no, initial);
    }

    /** 安全管理员设置平台账号的三员角色（传 null 表示收回）。 */
    @Transactional
    public void setPlatformRole(BasiraContext actor, String accountId, String roleCode) {
        Account a = requireAccount(accountId);
        if (!a.isPlatform()) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.sod.platform_role_org_account"));
        }
        notSelf(actor, accountId);
        List<String> current = accounts.roleIds(accountId);
        PlatformRole target = roleCode == null ? null : PlatformRole.fromCode(roleCode)
                .orElseThrow(() -> new BasiraException(IamErrors.BAD_ROLE));
        for (String r : current) {
            if (target == null || !r.equals(target.roleId())) {
                ensureNotLastHolder(r, accountId);
            }
        }
        replaceRoles(actor, a, target == null ? List.of() : List.of(target.roleId()));
    }

    /** 安全管理员设置某组织的组织管理员（完整列表）。只有业务组织（TENANT）设组织管理员。 */
    @Transactional
    public void setOrgAdmins(BasiraContext actor, String orgId, Collection<String> accountIds) {
        if (!"TENANT".equals(orgs.get(orgId).type())) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.org.no_org_admin"));
        }
        setRoleHolders(actor, orgId, OrgRoleCode.roleId(orgId, OrgRoleCode.ORG_ADMIN), accountIds,
                Msg.of("iam.sod.org_admin_same_org"));
        // 组织管理员强制双因素（账号权限设计 1.7）：下次登录时要求绑定。收回组织管理员时不自动关闭。
        for (String id : new LinkedHashSet<>(accountIds)) {
            jdbc.update("UPDATE iam_account SET mfa_required = TRUE, updated_at = now() WHERE id = ? AND NOT mfa_required", id);
        }
    }

    /** 安全管理员设置公共数据管理员（完整列表）。账号必须属于 PUBLIC 组织，由系统管理员事先创建。 */
    @Transactional
    public void setPublicCurators(BasiraContext actor, Collection<String> accountIds) {
        setRoleHolders(actor, OrgRoleCode.PUBLIC_ORG, OrgRoleCode.PUBLIC_CURATOR_ROLE_ID, accountIds,
                Msg.of("iam.sod.curator_public_account"));
    }

    /** 把某个角色的持有人设为给定的完整列表：新增的授予，不在列表中的收回。 */
    private void setRoleHolders(BasiraContext actor, String orgId, String roleId, Collection<String> accountIds,
                                Msg wrongOrg) {
        Set<String> wanted = new LinkedHashSet<>(accountIds);
        for (String id : wanted) {
            Account a = requireAccount(id);
            if (!orgId.equals(a.orgId())) {
                throw new BasiraException(IamErrors.SOD_VIOLATION, wrongOrg);
            }
            notSelf(actor, id);
        }
        List<String> holders = jdbc.queryForList("SELECT account_id FROM iam_account_role WHERE role_id = ?",
                String.class, roleId);
        for (String h : holders) {
            if (!wanted.contains(h)) {
                jdbc.update("DELETE FROM iam_account_role WHERE account_id = ? AND role_id = ?", h, roleId);
                authzChanged(h);
            }
        }
        for (String id : wanted) {
            if (!holders.contains(id)) {
                jdbc.update("INSERT INTO iam_account_role (account_id, role_id, org_id, granted_by) VALUES (?, ?, ?, ?)",
                        id, roleId, orgId, actor.actorId());
                authzChanged(id);
            }
        }
    }

    /** 组织管理员设置本组织账号的角色（不能授予组织管理员，不能改自己）。 */
    @Transactional
    public void setOrgRoles(BasiraContext actor, String accountId, Collection<String> roleIds) {
        Account a = requireAccount(accountId);
        requireSameOrg(actor, a);
        notSelf(actor, accountId);
        String adminRole = OrgRoleCode.roleId(a.orgId(), OrgRoleCode.ORG_ADMIN);
        List<String> wanted = new ArrayList<>(new LinkedHashSet<>(roleIds));
        for (String r : wanted) {
            if (r.equals(adminRole)) {
                throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.sod.org_admin_by_sec_admin"));
            }
            Integer ok = jdbc.queryForObject("SELECT count(*) FROM iam_role WHERE id = ? AND org_id = ? AND status = 'ACTIVE'",
                    Integer.class, r, a.orgId());
            if (ok == 0) {
                throw new BasiraException(IamErrors.BAD_ROLE, Msg.of("iam.role.not_in_org"), Map.of("role", r));
            }
        }
        // 组织管理员角色保持不变
        if (accounts.roleIds(accountId).contains(adminRole)) {
            wanted.add(adminRole);
        }
        replaceRoles(actor, a, wanted);
    }

    @Transactional
    public void disable(BasiraContext actor, String accountId, boolean orgScoped) {
        Account a = requireAccount(accountId);
        if (orgScoped) {
            requireSameOrg(actor, a);
        }
        notSelf(actor, accountId);
        for (String r : accounts.roleIds(accountId)) {
            ensureNotLastHolder(r, accountId);
        }
        if (jdbc.update("UPDATE iam_account SET status = 'DISABLED', updated_at = now(), version = version + 1 "
                + "WHERE id = ? AND status <> 'DISABLED'", accountId) == 0) {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
        accounts.bumpAuthzVersion(accountId);
        sessions.revokeAll(accountId, "ACCOUNT_DISABLED");
        events.publish("iam.events", accountId, "iam.account.disabled", Map.of("account_id", accountId, "org_id", a.orgId()));
    }

    /**
     * 解锁：账号整体锁定和三员的来源锁定一并清除。停用的账号不会被写成 LOCKED（见 AccountRepository.recordFailure），
     * 所以不会在这里被恢复。
     */
    @Transactional
    public void unlock(String accountId) {
        int sources = accounts.clearSourceLocks(accountId);
        int whole = jdbc.update("UPDATE iam_account SET status = 'ACTIVE', failed_attempts = 0, locked_until = NULL, "
                + "updated_at = now() WHERE id = ? AND status = 'LOCKED'", accountId);
        if (sources == 0 && whole == 0) {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
    }

    /** 服务端应急解锁（安全管理员全部被锁时使用），见 {@code EmergencyUnlockRunner}。返回是否有锁定被解除。 */
    @Transactional
    public boolean emergencyUnlock(String employeeNo) {
        Account a = accounts.findByEmployeeNo(employeeNo).orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
        int sources = accounts.clearSourceLocks(a.id());
        int whole = jdbc.update("UPDATE iam_account SET status = 'ACTIVE', failed_attempts = 0, locked_until = NULL, "
                + "updated_at = now() WHERE id = ? AND status = 'LOCKED'", a.id());
        return sources + whole > 0;
    }

    /**
     * 安全管理员重置密码和双因素：只能作用于平台账号（三员）和组织管理员。
     * 普通账号由本组织的组织管理员重置（账号权限设计 1.7），安全管理员不能借此接管业务账号。
     */
    @Transactional
    public String resetAdminCredentials(BasiraContext actor, String accountId) {
        requireAdminTarget(accountId);
        return resetPassword(actor, accountId, true, false);
    }

    /** 安全管理员重置凭据的对象只能是三员和组织管理员。 */
    public Account requireAdminTarget(String accountId) {
        Account a = requireAccount(accountId);
        if (!a.isPlatform() && !accounts.roleIds(accountId).contains(OrgRoleCode.roleId(a.orgId(), OrgRoleCode.ORG_ADMIN))) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.sod.reset_admin_only"));
        }
        return a;
    }

    /** 重置密码（可同时重置双因素）：生成新的一次性密码，所有会话下线。停用的账号重置后仍是停用。 */
    @Transactional
    public String resetPassword(BasiraContext actor, String accountId, boolean resetMfa, boolean orgScoped) {
        Account a = requireAccount(accountId);
        if (orgScoped) {
            requireSameOrg(actor, a);
        }
        notSelf(actor, accountId);
        String initial = initialPassword();
        jdbc.update("""
                UPDATE iam_account SET password_hash = ?, password_changed_at = ?, must_change_password = TRUE,
                  failed_attempts = 0, locked_until = NULL,
                  status = CASE WHEN status = 'LOCKED' THEN 'ACTIVE' ELSE status END,
                  updated_at = now(), version = version + 1 WHERE id = ?""",
                hasher.hash(initial), Timestamp.from(clock.instant()), accountId);
        if (resetMfa) {
            mfa.reset(accountId);
        }
        sessions.revokeAll(accountId, "PASSWORD_RESET");
        // 通知本人（评审 Z05）：本人下次登录在消息中心看到；org_id 让通知服务写到本人所在组织
        events.publish("iam.events", accountId, resetMfa ? "iam.account.mfa-reset" : "iam.account.password-reset",
                Map.of("account_id", accountId, "org_id", a.orgId(), "actor_id", actor.actorId()));
        return initial;
    }

    // ---------------------------------------------------------------

    private void replaceRoles(BasiraContext actor, Account a, List<String> roleIds) {
        List<String> current = accounts.roleIds(a.id());
        if (Set.copyOf(current).equals(Set.copyOf(roleIds))) {
            return;
        }
        jdbc.update("DELETE FROM iam_account_role WHERE account_id = ?", a.id());
        for (String r : roleIds) {
            jdbc.update("INSERT INTO iam_account_role (account_id, role_id, org_id, granted_by) VALUES (?, ?, ?, ?)",
                    a.id(), r, a.orgId(), actor.actorId());
        }
        authzChanged(a.id());
    }

    private void authzChanged(String accountId) {
        accounts.bumpAuthzVersion(accountId);
        events.publish("iam.events", accountId, "iam.account.authz-changed", Map.of("account_id", accountId));
    }

    private void ensureNotLastHolder(String roleId, String leavingAccountId) {
        if (!roleId.startsWith("ROLE-")) {
            return;
        }
        Integer others = jdbc.queryForObject("""
                SELECT count(*) FROM iam_account_role ar JOIN iam_account a ON a.id = ar.account_id
                WHERE ar.role_id = ? AND ar.account_id <> ? AND a.status <> 'DISABLED'""",
                Integer.class, roleId, leavingAccountId);
        if (others == 0) {
            throw new BasiraException(IamErrors.LAST_HOLDER, Map.of("role", roleId));
        }
    }

    private Account requireAccount(String id) {
        return accounts.findById(id).orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
    }

    private static void requireSameOrg(BasiraContext actor, Account a) {
        if (!actor.orgId().equals(a.orgId())) {
            throw new BasiraException(IamErrors.OUT_OF_ORG);
        }
    }

    private static void notSelf(BasiraContext actor, String accountId) {
        if (actor.actorId().equals(accountId)) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.sod.self"));
        }
    }

    /** 16 位初始密码，保证包含大小写字母、数字、符号。 */
    static String initialPassword() {
        String[] sets = {"ABCDEFGHJKLMNPQRSTUVWXYZ", "abcdefghijkmnpqrstuvwxyz", "23456789", "!@#$%^&*-_=+"};
        List<Character> chars = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            String set = sets[i < 4 ? i : RANDOM.nextInt(sets.length)];
            chars.add(set.charAt(RANDOM.nextInt(set.length())));
        }
        java.util.Collections.shuffle(chars, RANDOM);
        StringBuilder sb = new StringBuilder();
        chars.forEach(sb::append);
        return sb.toString();
    }
}
