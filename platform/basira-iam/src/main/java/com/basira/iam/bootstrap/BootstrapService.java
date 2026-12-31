package com.basira.iam.bootstrap;

import com.basira.iam.account.AccountAdminService;
import com.basira.iam.domain.IamErrors;
import com.basira.iam.domain.PlatformRole;
import com.basira.sdk.core.error.BasiraException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 平台初始化：创建三员的初始账号（各一个），只能执行一次。
 * 由安装命令调用（{@code --iam.bootstrap.sys-admin=工号 ...}），初始密码只输出一次。
 */
@Service
public class BootstrapService {

    private final JdbcTemplate jdbc;
    private final AccountAdminService accounts;
    private final com.basira.iam.account.AccountRepository repo;
    private final com.basira.iam.auth.IamAudit audit;

    public BootstrapService(JdbcTemplate jdbc, AccountAdminService accounts, com.basira.iam.account.AccountRepository repo,
                            com.basira.iam.auth.IamAudit audit) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.repo = repo;
        this.audit = audit;
    }

    /** 初始化结果：每个角色一项，分别交给本人（评审 Z21）。 */
    public record Issued(String employeeNo, String accountId, PlatformRole role, String initialPassword) {
    }

    /** @return 工号 → 初始密码 */
    @Transactional
    public Map<String, String> bootstrap(String sysAdminNo, String secAdminNo, String auditorNo) {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(hashtext('iam.bootstrap'))", Object.class);
        if (jdbc.queryForObject("SELECT count(*) FROM iam_account WHERE org_id = 'PLATFORM'", Integer.class) > 0) {
            throw new BasiraException(IamErrors.ALREADY_BOOTSTRAPPED);
        }
        Map<String, String> result = new LinkedHashMap<>();
        create(sysAdminNo, "系统管理员", PlatformRole.SYS_ADMIN, result);
        create(secAdminNo, "安全管理员", PlatformRole.SEC_ADMIN, result);
        create(auditorNo, "安全审计员", PlatformRole.SEC_AUDITOR, result);
        return result;
    }

    /** 与 {@link #bootstrap} 相同，但按角色返回（工号、账号 ID、角色、初始密码）。 */
    @Transactional
    public java.util.List<Issued> bootstrapByRole(String sysAdminNo, String secAdminNo, String auditorNo) {
        Map<String, String> pw = bootstrap(sysAdminNo, secAdminNo, auditorNo);
        java.util.List<Issued> out = new java.util.ArrayList<>();
        PlatformRole[] roles = {PlatformRole.SYS_ADMIN, PlatformRole.SEC_ADMIN, PlatformRole.SEC_AUDITOR};
        int i = 0;
        for (var e : pw.entrySet()) {
            String id = jdbc.queryForObject("SELECT id FROM iam_account WHERE employee_no = ?", String.class, e.getKey());
            PlatformRole role = roles[i++];
            out.add(new Issued(e.getKey(), id, role, e.getValue()));
            // 初始化记入审计（评审 Z21），与建号同一事务
            repo.findById(id).ifPresent(a -> audit.authDurable(a, e.getKey(), "iam.platform.bootstrap",
                    com.basira.sdk.audit.AuditEvent.Outcome.SUCCESS, role.name(), "console"));
        }
        return out;
    }

    private void create(String no, String name, PlatformRole role, Map<String, String> out) {
        var c = accounts.create("PLATFORM", no, name, true, "install");
        jdbc.update("INSERT INTO iam_account_role (account_id, role_id, org_id, granted_by) VALUES (?, ?, 'PLATFORM', 'install')",
                c.accountId(), role.roleId());
        out.put(c.employeeNo(), c.initialPassword());
    }
}
