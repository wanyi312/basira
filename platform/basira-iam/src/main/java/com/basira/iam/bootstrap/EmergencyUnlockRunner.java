package com.basira.iam.bootstrap;

import com.basira.iam.account.AccountAdminService;
import com.basira.iam.account.AccountRepository;
import com.basira.iam.auth.IamAudit;
import com.basira.sdk.audit.AuditEvent.Outcome;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 应急解锁（安全管理员全部被锁、无人能在管理台解锁时使用），在服务器上以运维身份执行一次后退出：
 * <pre>
 * kubectl -n basira-app exec deploy/basira-iam -- java -cp @/app/jib-classpath-file com.basira.iam.IamApplication \
 *   --spring.main.web-application-type=none --iam.emergency-unlock=A002
 * </pre>
 * 解锁记入审计（iam.account.emergency-unlock），之后应尽快查明锁定原因。
 */
@Component
@ConditionalOnProperty(prefix = "iam", name = "emergency-unlock")
public class EmergencyUnlockRunner implements ApplicationRunner {

    private final AccountAdminService admin;
    private final AccountRepository accounts;
    private final IamAudit audit;
    private final Environment env;
    private final ConfigurableApplicationContext context;

    public EmergencyUnlockRunner(AccountAdminService admin, AccountRepository accounts, IamAudit audit, Environment env,
                                 ConfigurableApplicationContext context) {
        this.admin = admin;
        this.accounts = accounts;
        this.audit = audit;
        this.env = env;
        this.context = context;
    }

    @Override
    public void run(ApplicationArguments args) {
        String no = env.getRequiredProperty("iam.emergency-unlock").trim();
        boolean done = com.basira.iam.config.SystemContext.call(() -> {
            boolean r = admin.emergencyUnlock(no);
            accounts.findByEmployeeNo(no).ifPresent(a ->
                    audit.authDurable(a, no, "iam.account.emergency-unlock", Outcome.SUCCESS, r ? "UNLOCKED" : "NOT_LOCKED", "console"));
            return r;
        });
        System.out.println(done ? "==== 已解锁 " + no + " ====" : "==== " + no + " 没有被锁定 ====");
        if (env.getProperty("iam.emergency-unlock-exit", Boolean.class, true)) {
            System.exit(SpringApplication.exit(context, () -> 0));
        }
    }
}
