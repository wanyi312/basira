package com.basira.iam.auth;

import com.basira.iam.domain.Totp;
import com.basira.sdk.core.crypto.Digests;
import com.basira.sdk.core.crypto.FieldCipher;
import com.basira.sdk.core.id.Ids;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** TOTP 绑定与校验、恢复码。种子用字段加密存储；恢复码只存 SHA-256（高熵随机串，无需慢哈希）。 */
@Service
public class MfaService {

    public static final String ISSUER = "Basira";
    private static final int RECOVERY_CODES = 10;
    private static final String ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Enrollment(String otpauthUri, String secret) {
    }

    private final JdbcTemplate jdbc;
    private final FieldCipher cipher;
    private final Clock clock;

    public MfaService(JdbcTemplate jdbc, FieldCipher cipher, Clock clock) {
        this.jdbc = jdbc;
        this.cipher = cipher;
        this.clock = clock;
    }

    public boolean hasActive(String accountId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM iam_mfa_credential WHERE account_id = ? AND status = 'ACTIVE')",
                Boolean.class, accountId));
    }

    /** 开始绑定：生成新种子（替换未完成的绑定）。 */
    public Enrollment begin(String accountId, String employeeNo) {
        jdbc.update("DELETE FROM iam_mfa_credential WHERE account_id = ? AND status = 'PENDING'", accountId);
        byte[] secret = Totp.newSecret();
        jdbc.update("INSERT INTO iam_mfa_credential (id, account_id, type, secret_enc, status) VALUES (?, ?, 'TOTP', ?, 'PENDING')",
                Ids.next("MFA"), accountId, cipher.encrypt(secret));
        return new Enrollment(Totp.otpauthUri(ISSUER, employeeNo, secret), Totp.base32(secret));
    }

    /**
     * 用第一个动态口令确认绑定。
     *
     * @return 恢复码明文（只展示一次）；口令错误时为空列表
     */
    public List<String> confirm(String accountId, String code) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, secret_enc FROM iam_mfa_credential WHERE account_id = ? AND status = 'PENDING' FOR UPDATE",
                accountId);
        if (rows.isEmpty()) {
            return List.of();
        }
        byte[] secret = cipher.decrypt((byte[]) rows.get(0).get("secret_enc"));
        OptionalLong step = Totp.verify(secret, code, clock.instant(), -1);
        if (step.isEmpty()) {
            return List.of();
        }
        jdbc.update("UPDATE iam_mfa_credential SET status = 'REVOKED' WHERE account_id = ? AND status = 'ACTIVE'", accountId);
        jdbc.update("UPDATE iam_mfa_credential SET status = 'ACTIVE', bound_at = ?, last_used_step = ? WHERE id = ?",
                Timestamp.from(clock.instant()), step.getAsLong(), rows.get(0).get("id"));
        return newRecoveryCodes(accountId);
    }

    /** 校验动态口令（6 位数字）或恢复码。成功后记录已使用的步长或作废恢复码，防止重放。 */
    public boolean verify(String accountId, String code) {
        if (code != null && code.matches("\\d{6}")) {
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT id, secret_enc, last_used_step FROM iam_mfa_credential
                    WHERE account_id = ? AND status = 'ACTIVE' FOR UPDATE""", accountId);
            if (rows.isEmpty()) {
                return false;
            }
            Number last = (Number) rows.get(0).get("last_used_step");
            OptionalLong step = Totp.verify(cipher.decrypt((byte[]) rows.get(0).get("secret_enc")), code,
                    clock.instant(), last == null ? -1 : last.longValue());
            if (step.isEmpty()) {
                return false;
            }
            jdbc.update("UPDATE iam_mfa_credential SET last_used_step = ? WHERE id = ?", step.getAsLong(),
                    rows.get(0).get("id"));
            return true;
        }
        String normalized = code == null ? "" : code.replace("-", "").trim().toUpperCase();
        return jdbc.update("""
                UPDATE iam_mfa_recovery_code SET used_at = ?
                WHERE account_id = ? AND code_hash = ? AND used_at IS NULL""",
                Timestamp.from(clock.instant()), accountId, Digests.sha256Hex(normalized)) == 1;
    }

    /** 本人查看双因素状态。 */
    public Map<String, Object> status(String accountId) {
        Map<String, Object> m = new java.util.LinkedHashMap<>(jdbc.queryForMap("""
                SELECT a.mfa_required AS required,
                       (SELECT bound_at FROM iam_mfa_credential c WHERE c.account_id = a.id AND c.status = 'ACTIVE') AS bound_at,
                       (SELECT count(*) FROM iam_mfa_recovery_code r WHERE r.account_id = a.id AND r.used_at IS NULL)
                         AS recovery_codes_left,
                       EXISTS (SELECT 1 FROM iam_mfa_credential c WHERE c.account_id = a.id AND c.status = 'PENDING')
                         AS pending
                FROM iam_account a WHERE a.id = ?""", accountId));
        m.put("bound", m.get("bound_at") != null);
        return m;
    }

    /** 重新生成恢复码（旧的全部作废），明文只返回一次。 */
    public List<String> regenerateRecoveryCodes(String accountId) {
        return newRecoveryCodes(accountId);
    }

    /** 管理员重置：作废双因素和恢复码，下次登录重新绑定。 */
    public void reset(String accountId) {
        jdbc.update("UPDATE iam_mfa_credential SET status = 'REVOKED' WHERE account_id = ? AND status <> 'REVOKED'", accountId);
        jdbc.update("DELETE FROM iam_mfa_recovery_code WHERE account_id = ?", accountId);
    }

    private List<String> newRecoveryCodes(String accountId) {
        jdbc.update("DELETE FROM iam_mfa_recovery_code WHERE account_id = ?", accountId);
        List<String> codes = new ArrayList<>();
        for (int i = 0; i < RECOVERY_CODES; i++) {
            StringBuilder sb = new StringBuilder();
            for (int j = 0; j < 10; j++) {
                sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
            }
            String raw = sb.toString();
            jdbc.update("INSERT INTO iam_mfa_recovery_code (account_id, code_hash) VALUES (?, ?)",
                    accountId, Digests.sha256Hex(raw));
            codes.add(raw.substring(0, 5) + "-" + raw.substring(5));
        }
        return codes;
    }
}
