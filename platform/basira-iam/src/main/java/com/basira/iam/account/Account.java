package com.basira.iam.account;

import java.time.Instant;

/** iam_account 的一行（不含加密的联系方式）。 */
public record Account(
        String id,
        String orgId,
        String employeeNo,
        String displayName,
        String accountType,
        String status,
        String passwordHash,
        Instant passwordChangedAt,
        boolean mustChangePassword,
        int failedAttempts,
        Instant lockedUntil,
        boolean mfaRequired,
        int authzVersion) {

    public static final String COLUMNS = "id, org_id, employee_no, display_name, account_type, status, password_hash, "
            + "password_changed_at, must_change_password, failed_attempts, locked_until, mfa_required, authz_version";

    public boolean isPlatform() {
        return "PLATFORM".equals(accountType);
    }

    /** 停用的账号仍按失败次数限速（状态保持 DISABLED，只记 locked_until），防止对停用账号无限试密码。 */
    public boolean isLockedAt(Instant now) {
        if ("DISABLED".equals(status)) {
            return lockedUntil != null && lockedUntil.isAfter(now);
        }
        // locked_until 为空表示不自动解锁（三员被整体锁定时），须安全管理员解锁
        return "LOCKED".equals(status) && (lockedUntil == null || lockedUntil.isAfter(now));
    }
}
