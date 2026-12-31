package com.basira.iam.account;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.DataClassRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AccountRepository {

    private static final DataClassRowMapper<Account> MAPPER = new DataClassRowMapper<>(Account.class);
    private final JdbcTemplate jdbc;

    public AccountRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Account> findByEmployeeNo(String employeeNo) {
        return jdbc.query("SELECT " + Account.COLUMNS + " FROM iam_account WHERE employee_no = ?", MAPPER, employeeNo)
                .stream().findFirst();
    }

    public Optional<Account> findById(String id) {
        return jdbc.query("SELECT " + Account.COLUMNS + " FROM iam_account WHERE id = ?", MAPPER, id).stream().findFirst();
    }

    /** 行锁读取，用于登录失败计数等并发敏感的更新。 */
    public Optional<Account> lockById(String id) {
        return jdbc.query("SELECT " + Account.COLUMNS + " FROM iam_account WHERE id = ? FOR UPDATE", MAPPER, id)
                .stream().findFirst();
    }

    /** 账号所属组织是否可用（停用、归档的组织不能登录、刷新令牌）。 */
    public boolean orgActive(String orgId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM iam_org WHERE id = ? AND status = 'ACTIVE')", Boolean.class, orgId));
    }

    public List<String> roleIds(String accountId) {
        return jdbc.queryForList("""
                SELECT ar.role_id FROM iam_account_role ar JOIN iam_role r ON r.id = ar.role_id
                WHERE ar.account_id = ? AND r.status = 'ACTIVE' ORDER BY ar.role_id""", String.class, accountId);
    }

    public void recordFailure(String id, int failures, Instant lockedUntil) {
        jdbc.update("""
                UPDATE iam_account SET failed_attempts = ?, locked_until = ?,
                  status = CASE WHEN status = 'DISABLED' THEN 'DISABLED'
                                WHEN ?::timestamptz IS NOT NULL THEN 'LOCKED' ELSE status END, updated_at = now()
                WHERE id = ?""", failures, ts(lockedUntil), ts(lockedUntil), id);
    }

    /** 锁定且不自动解锁（locked_until 为空）；停用的账号保持停用。 */
    public void lockIndefinitely(String id) {
        jdbc.update("""
                UPDATE iam_account SET status = 'LOCKED', locked_until = NULL, failed_attempts = 0, updated_at = now()
                WHERE id = ? AND status <> 'DISABLED'""", id);
    }

    // ---------------------------------------------------------------- 三员：按来源计数

    /** 该来源是否已被锁定（三员）。 */
    public boolean sourceLocked(String accountId, String ip) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM iam_login_source_lock WHERE account_id = ? AND client_ip = ? AND locked_at IS NOT NULL)""",
                Boolean.class, accountId, src(ip)));
    }

    /** 该来源失败次数加 1，返回累计次数；达到上限时锁定该来源（不自动解锁）。 */
    public int recordSourceFailure(String accountId, String ip, int maxFailures, Instant now) {
        return jdbc.queryForObject("""
                INSERT INTO iam_login_source_lock (account_id, client_ip, failures, locked_at, updated_at)
                VALUES (?, ?, 1, CASE WHEN 1 >= ? THEN ?::timestamptz END, ?)
                ON CONFLICT (account_id, client_ip) DO UPDATE SET failures = iam_login_source_lock.failures + 1,
                  locked_at = coalesce(iam_login_source_lock.locked_at,
                    CASE WHEN iam_login_source_lock.failures + 1 >= ? THEN EXCLUDED.updated_at END),
                  updated_at = EXCLUDED.updated_at
                RETURNING failures""", Integer.class, accountId, src(ip), maxFailures, ts(now), ts(now), maxFailures);
    }

    public void clearSourceFailures(String accountId, String ip) {
        jdbc.update("DELETE FROM iam_login_source_lock WHERE account_id = ? AND client_ip = ? AND locked_at IS NULL",
                accountId, src(ip));
    }

    /** 解锁：清除该账号的全部来源锁定，返回清除的条数。 */
    public int clearSourceLocks(String accountId) {
        return jdbc.update("DELETE FROM iam_login_source_lock WHERE account_id = ?", accountId);
    }

    private static String src(String ip) {
        return ip == null || ip.isBlank() ? "unknown" : ip.length() > 64 ? ip.substring(0, 64) : ip;
    }

    /** 全部鉴别步骤完成后调用：清零失败次数，锁定到期的账号恢复正常（停用的账号保持停用）。 */
    public void recordSuccess(String id, String ip, Instant now) {
        jdbc.update("""
                UPDATE iam_account SET failed_attempts = 0, locked_until = NULL,
                  status = CASE WHEN status = 'LOCKED' THEN 'ACTIVE' ELSE status END,
                  last_login_at = ?, last_login_ip = ?, updated_at = now() WHERE id = ?""", ts(now), ip, id);
    }

    public void updatePassword(String id, String hash, Instant now) {
        jdbc.update("""
                UPDATE iam_account SET password_hash = ?, password_changed_at = ?, must_change_password = FALSE,
                  updated_at = now(), version = version + 1 WHERE id = ?""", hash, ts(now), id);
        jdbc.update("INSERT INTO iam_password_history (account_id, password_hash, created_at) VALUES (?, ?, ?)",
                id, hash, ts(now));
    }

    public List<String> recentPasswordHashes(String id, int n) {
        return jdbc.queryForList("SELECT password_hash FROM iam_password_history WHERE account_id = ? "
                + "ORDER BY created_at DESC LIMIT ?", String.class, id, n);
    }

    /** 角色或状态变化后调用：旧令牌在下一次请求时失效。 */
    public void bumpAuthzVersion(String id) {
        jdbc.update("UPDATE iam_account SET authz_version = authz_version + 1, updated_at = now() WHERE id = ?", id);
    }

    static java.sql.Timestamp ts(Instant i) {
        return i == null ? null : java.sql.Timestamp.from(i);
    }
}
