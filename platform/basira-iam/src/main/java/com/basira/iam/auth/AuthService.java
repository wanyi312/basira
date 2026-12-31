package com.basira.iam.auth;

import com.basira.iam.account.Account;
import com.basira.iam.account.AccountRepository;
import com.basira.iam.auth.LoginTicketService.Purpose;
import com.basira.iam.config.SecurityPolicyStore;
import com.basira.iam.domain.IamErrors;
import com.basira.iam.domain.OrgRoleCode;
import com.basira.iam.domain.PasswordPolicy;
import com.basira.sdk.audit.AuditEvent.Outcome;
import com.basira.sdk.core.crypto.PasswordHasher;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 登录流程：工号 + 密码 → [双因素绑定 / 双因素校验] → [首次或到期改密] → 签发令牌。
 * 每一步完成后返回下一步的一次性票据；全部完成才创建会话。平台账号（三员）强制双因素。
 */
@Service
public class AuthService {

    public enum Step { DONE, MFA_REQUIRED, MFA_ENROLL_REQUIRED, PASSWORD_CHANGE_REQUIRED }

    public record LoginResult(Step step, String ticket, Tokens tokens, List<String> recoveryCodes) {
        static LoginResult next(Step s, String ticket) {
            return new LoginResult(s, ticket, null, null);
        }
    }

    public record Tokens(String accessToken, Instant accessExpiresAt, String refreshToken, Instant sessionExpiresAt) {
    }

    /** 用于账号不存在时做一次同等耗时的哈希比较，避免通过响应时间判断工号是否存在。 */
    private final String dummyHash;

    private final AccountRepository accounts;
    private final PasswordHasher hasher;
    private final SecurityPolicyStore policies;
    private final LoginTicketService tickets;
    private final MfaService mfa;
    private final SessionService sessions;
    private final TokenService tokens;
    private final IamAudit audit;
    private final Clock clock;

    public AuthService(AccountRepository accounts, PasswordHasher hasher, SecurityPolicyStore policies,
                       LoginTicketService tickets, MfaService mfa, SessionService sessions, TokenService tokens,
                       IamAudit audit, Clock clock) {
        this.accounts = accounts;
        this.hasher = hasher;
        this.policies = policies;
        this.tickets = tickets;
        this.mfa = mfa;
        this.sessions = sessions;
        this.tokens = tokens;
        this.audit = audit;
        this.clock = clock;
        this.dummyHash = hasher.hash(SessionService.newSecret());
    }

    @Transactional(noRollbackFor = BasiraException.class)
    public LoginResult login(String employeeNo, String password, String ip, String userAgent) {
        Instant now = clock.instant();
        Account a = accounts.findByEmployeeNo(employeeNo == null ? "" : employeeNo.trim())
                .flatMap(x -> accounts.lockById(x.id())).orElse(null);
        if (a == null) {
            hasher.matches(password == null ? "" : password, dummyHash);
            audit.auth(null, employeeNo, "iam.auth.login", Outcome.FAILURE, "UNKNOWN_ACCOUNT", ip);
            throw new BasiraException(IamErrors.BAD_CREDENTIALS);
        }
        if (locked(a, now, ip)) {
            audit.auth(a, employeeNo, "iam.auth.login", Outcome.DENIED, "LOCKED", ip);
            throw new BasiraException(IamErrors.ACCOUNT_LOCKED);
        }
        if (!hasher.matches(password == null ? "" : password, a.passwordHash())) {
            recordFailure(a, now, ip, "BAD_PASSWORD");
            throw new BasiraException(IamErrors.BAD_CREDENTIALS);
        }
        // 密码正确后才提示停用，避免泄露账号状态
        if ("DISABLED".equals(a.status())) {
            audit.auth(a, employeeNo, "iam.auth.login", Outcome.DENIED, "DISABLED", ip);
            throw new BasiraException(IamErrors.ACCOUNT_DISABLED);
        }
        if (!accounts.orgActive(a.orgId())) {
            audit.auth(a, employeeNo, "iam.auth.login", Outcome.DENIED, "ORG_DISABLED", ip);
            throw new BasiraException(IamErrors.ACCOUNT_DISABLED);
        }
        // 还要过双因素时不清零失败次数：否则每输错几次动态口令再输一次正确口令，计数永远到不了上限（R3-P13）。
        // 失败次数在双因素通过后清零（verifyMfa、confirmEnroll）。
        if (!mfaNeeded(a)) {
            succeeded(a, ip, now);
        }
        audit.auth(a, employeeNo, "iam.auth.password", Outcome.SUCCESS, null, ip);
        return nextStep(a, false, ip, userAgent);
    }

    @Transactional(noRollbackFor = BasiraException.class)
    public LoginResult verifyMfa(String ticket, String code, String ip, String userAgent) {
        Account a = accounts.lockById(tickets.peek(ticket, Purpose.MFA_VERIFY)).orElseThrow();
        // 票据有效期内账号可能已被锁定或停用：锁定期间不再接受动态口令
        if (locked(a, clock.instant(), ip)) {
            throw new BasiraException(IamErrors.ACCOUNT_LOCKED);
        }
        if (!"ACTIVE".equals(a.status()) && !"LOCKED".equals(a.status())) {
            throw new BasiraException(IamErrors.ACCOUNT_DISABLED);
        }
        if (!mfa.verify(a.id(), code)) {
            recordFailure(a, clock.instant(), ip, "BAD_OTP");
            throw new BasiraException(IamErrors.BAD_OTP);
        }
        tickets.consume(ticket, Purpose.MFA_VERIFY);
        succeeded(a, ip, clock.instant());
        audit.auth(a, a.employeeNo(), "iam.auth.mfa", Outcome.SUCCESS, null, ip);
        return nextStep(a, true, ip, userAgent);
    }

    @Transactional
    public MfaService.Enrollment beginEnroll(String ticket) {
        Account a = accounts.findById(tickets.peek(ticket, Purpose.MFA_ENROLL)).orElseThrow();
        return mfa.begin(a.id(), a.employeeNo());
    }

    @Transactional(noRollbackFor = BasiraException.class)
    public LoginResult confirmEnroll(String ticket, String code, String ip, String userAgent) {
        Account a = accounts.findById(tickets.peek(ticket, Purpose.MFA_ENROLL)).orElseThrow();
        List<String> recovery = mfa.confirm(a.id(), code);
        if (recovery.isEmpty()) {
            throw new BasiraException(IamErrors.BAD_OTP);
        }
        tickets.consume(ticket, Purpose.MFA_ENROLL);
        succeeded(a, ip, clock.instant());
        audit.auth(a, a.employeeNo(), "iam.mfa.bound", Outcome.SUCCESS, null, ip);
        LoginResult r = nextStep(a, true, ip, userAgent);
        return new LoginResult(r.step(), r.ticket(), r.tokens(), recovery);
    }

    @Transactional
    public LoginResult changePasswordByTicket(String ticket, String newPassword, String ip, String userAgent) {
        Account a = accounts.lockById(tickets.consume(ticket, Purpose.PASSWORD_CHANGE)).orElseThrow();
        setPassword(a, newPassword);
        audit.auth(a, a.employeeNo(), "iam.auth.password-changed", Outcome.SUCCESS, null, ip);
        return issue(accounts.findById(a.id()).orElseThrow(), ip, userAgent);
    }

    /** 已登录用户修改自己的密码；其他会话全部下线。 */
    @Transactional
    public void changePassword(String accountId, String sessionId, String oldPassword, String newPassword) {
        Account a = accounts.lockById(accountId).orElseThrow();
        if (!hasher.matches(oldPassword == null ? "" : oldPassword, a.passwordHash())) {
            throw new BasiraException(IamErrors.BAD_CREDENTIALS, Msg.of("iam.password.old_incorrect"));
        }
        setPassword(a, newPassword);
        sessions.revokeAll(accountId, "PASSWORD_CHANGED");
    }

    /** 校验策略和历史密码后设置新密码（管理员重置密码时也使用）。 */
    public void setPassword(Account a, String newPassword) {
        PasswordPolicy policy = policies.password();
        List<Msg> v = policy.violations(newPassword, a.employeeNo());
        if (v.isEmpty() && hasher.matches(newPassword, a.passwordHash())) {
            v = List.of(Msg.of("iam.password.same_as_current"));
        }
        if (v.isEmpty() && accounts.recentPasswordHashes(a.id(), policy.history()).stream()
                .anyMatch(h -> hasher.matches(newPassword, h))) {
            v = List.of(Msg.of("iam.password.reused", policy.history()));
        }
        if (!v.isEmpty()) {
            throw new BasiraException(IamErrors.WEAK_PASSWORD, v,
                    Map.of("violations", v.stream().map(Msg::key).toList()), null);
        }
        accounts.updatePassword(a.id(), hasher.hash(newPassword), clock.instant());
    }

    /** 不因业务异常回滚：检测到 refresh token 被重复使用时，注销会话必须生效。 */
    @Transactional(noRollbackFor = BasiraException.class)
    public Tokens refresh(String refreshToken) {
        SessionService.Issued s = sessions.rotate(refreshToken == null ? "" : refreshToken)
                .orElseThrow(() -> new BasiraException(IamErrors.BAD_REFRESH));
        Account a = accounts.findById(s.session().accountId()).orElseThrow();
        if (!"ACTIVE".equals(a.status())) {
            sessions.revoke(s.session().id(), "ACCOUNT_" + a.status());
            throw new BasiraException(IamErrors.BAD_REFRESH);
        }
        if (s.session().delegationId() == null && !accounts.orgActive(a.orgId())) {
            sessions.revoke(s.session().id(), "ORG_DISABLED");
            throw new BasiraException(IamErrors.BAD_REFRESH);
        }
        TokenService.DelegationClaim dlg = null;
        if (s.session().delegationId() != null) {
            dlg = delegationClaims.find(s.session().delegationId(), a.id()).orElse(null);
            if (dlg == null) {
                sessions.revoke(s.session().id(), "DELEGATION_ENDED");
                throw new BasiraException(IamErrors.DELEGATION_INACTIVE);
            }
        }
        var at = tokens.userToken(a, accounts.roleIds(a.id()), s.session().id(), dlg);
        return new Tokens(at.token(), at.expiresAt(), s.refreshToken(), s.session().expiresAt());
    }

    @Transactional
    public void logout(String sessionId) {
        sessions.revoke(sessionId, "LOGOUT");
    }

    // ---------------------------------------------------------------

    /** 代管访问的令牌信息查询，由代管模块提供（避免循环依赖，使用 setter 注入）。 */
    public interface DelegationClaims {
        java.util.Optional<TokenService.DelegationClaim> find(String grantId, String requesterId);
    }

    private DelegationClaims delegationClaims = (g, r) -> java.util.Optional.empty();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setDelegationClaims(DelegationClaims d) {
        this.delegationClaims = d;
    }

    private static boolean mfaNeeded(Account a) {
        return a.isPlatform() || a.mfaRequired();
    }

    /** 三员和组织管理员按“管理员”的并发会话上限（账号权限设计 1.7：只允许 1 个会话）。 */
    private boolean adminSessions(Account a) {
        return a.isPlatform() || accounts.roleIds(a.id()).contains(OrgRoleCode.roleId(a.orgId(), OrgRoleCode.ORG_ADMIN));
    }

    private LoginResult nextStep(Account a, boolean mfaDone, String ip, String userAgent) {
        if (mfaNeeded(a) && !mfaDone) {
            return mfa.hasActive(a.id())
                    ? LoginResult.next(Step.MFA_REQUIRED, tickets.issue(a.id(), Purpose.MFA_VERIFY))
                    : LoginResult.next(Step.MFA_ENROLL_REQUIRED, tickets.issue(a.id(), Purpose.MFA_ENROLL));
        }
        Duration maxAge = Duration.ofDays(policies.password().maxAgeDays());
        if (a.mustChangePassword() || a.passwordChangedAt().plus(maxAge).isBefore(clock.instant())) {
            return LoginResult.next(Step.PASSWORD_CHANGE_REQUIRED, tickets.issue(a.id(), Purpose.PASSWORD_CHANGE));
        }
        return issue(a, ip, userAgent);
    }

    private LoginResult issue(Account a, String ip, String userAgent) {
        SessionService.Issued s = sessions.create(a.id(), adminSessions(a), null, ip, userAgent);
        var at = tokens.userToken(a, accounts.roleIds(a.id()), s.session().id(), null);
        audit.auth(a, a.employeeNo(), "iam.auth.login", Outcome.SUCCESS, null, ip);
        return new LoginResult(Step.DONE, null,
                new Tokens(at.token(), at.expiresAt(), s.refreshToken(), s.session().expiresAt()), null);
    }

    /**
     * 已登录用户做敏感的自助操作（改绑、解绑双因素，重新生成恢复码）前再次确认身份：密码，以及已绑定时的动态口令或恢复码。
     * 失败计入登录失败次数（达到上限时锁定账号），返回 IAM-VALID-0009 而不是 401，避免前端当作登录失效。
     */
    @Transactional(noRollbackFor = BasiraException.class)
    public void confirmIdentity(String accountId, String password, String code, String ip) {
        Instant now = clock.instant();
        Account a = accounts.lockById(accountId).orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
        if (locked(a, now, ip)) {
            throw new BasiraException(IamErrors.ACCOUNT_LOCKED);
        }
        boolean ok = hasher.matches(password == null ? "" : password, a.passwordHash())
                && (!mfa.hasActive(a.id()) || mfa.verify(a.id(), code));
        if (!ok) {
            recordFailure(a, now, ip, "BAD_CONFIRMATION");
            throw new BasiraException(IamErrors.BAD_CONFIRMATION);
        }
    }

    /**
     * 三员（账号权限设计 1.7、评审 R8-P14）：失败按“账号 + 来源 IP”计数，同一来源达到上限只锁该来源，不自动解锁；
     * 外人只能锁住自己的来源，不能凭工号把三员锁住。各来源累计达到上限的 {@value #PLATFORM_ACCOUNT_FACTOR} 倍（分布式猜测）
     * 时锁定整个账号，同样不自动解锁。两种锁定都由安全管理员解锁，安全管理员全部被锁时用服务端应急命令解锁。
     */
    static final int PLATFORM_ACCOUNT_FACTOR = 4;

    /**
     * 是否启用三员按来源计数。依赖真实的客户端 IP：网关的 trusted-proxies 和入口（Ingress）都要能把客户端地址传进来，
     * 否则所有请求看起来来自同一个地址，按来源锁定就等于任何人都能把三员永久锁住。默认关闭（三员与普通账号一样，
     * 锁定 15 分钟后自动解锁），确认审计记录中的来源 IP 是真实客户端地址后再开启。
     */
    private boolean perSource = false;

    @org.springframework.beans.factory.annotation.Value("${iam.platform-lockout.per-source:false}")
    void setPerSource(boolean v) {
        this.perSource = v;
    }

    private boolean perSource(Account a) {
        return perSource && a.isPlatform();
    }

    private boolean locked(Account a, Instant now, String ip) {
        return a.isLockedAt(now) || (perSource(a) && accounts.sourceLocked(a.id(), ip));
    }

    private void succeeded(Account a, String ip, Instant now) {
        accounts.recordSuccess(a.id(), ip, now);
        if (perSource(a)) {
            accounts.clearSourceFailures(a.id(), ip);
        }
    }

    private void recordFailure(Account a, Instant now, String ip, String reason) {
        var lockout = policies.lockout();
        int failures = a.failedAttempts() + 1;
        audit.auth(a, a.employeeNo(), "iam.auth.login", Outcome.FAILURE, reason, ip);
        if (perSource(a)) {
            int fromSource = accounts.recordSourceFailure(a.id(), ip, lockout.maxFailures(), now);
            if (fromSource == lockout.maxFailures()) {
                audit.auth(a, a.employeeNo(), "iam.account.locked", Outcome.SUCCESS, "TOO_MANY_FAILURES_FROM_SOURCE", ip);
            }
            boolean lockAll = failures >= lockout.maxFailures() * PLATFORM_ACCOUNT_FACTOR;
            accounts.recordFailure(a.id(), failures, null);
            if (lockAll) {
                accounts.lockIndefinitely(a.id());
                audit.auth(a, a.employeeNo(), "iam.account.locked", Outcome.SUCCESS, "TOO_MANY_FAILURES", ip);
            }
            return;
        }
        Instant lockedUntil = failures >= lockout.maxFailures() ? now.plus(lockout.lockDuration()) : null;
        accounts.recordFailure(a.id(), lockedUntil == null ? failures : 0, lockedUntil);
        if (lockedUntil != null) {
            audit.auth(a, a.employeeNo(), "iam.account.locked", Outcome.SUCCESS, "TOO_MANY_FAILURES", ip);
        }
    }
}
