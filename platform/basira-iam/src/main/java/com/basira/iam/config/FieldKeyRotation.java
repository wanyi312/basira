package com.basira.iam.config;

import com.basira.sdk.core.crypto.FieldCipher;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 字段加密密钥轮换后的后台重新加密：把旧密钥加密的列逐批用当前密钥重新加密。
 * 轮换步骤：在 {@code IAM_FIELD_KEYS} 最前面加入新密钥（旧密钥保留在后面）并重启 → 本任务逐步重新加密 →
 * 日志出现 “field keys: all current” 之后才能从配置中删除旧密钥。
 * 每次更新都带上旧密文作为条件，多个实例同时运行也不会覆盖彼此的结果。
 */
@Component
public class FieldKeyRotation {

    private static final Logger log = LoggerFactory.getLogger(FieldKeyRotation.class);
    private static final int BATCH = 200;

    /** 表、主键列、加密列。 */
    record Column(String table, String id, String column) {
    }

    static final List<Column> COLUMNS = List.of(
            new Column("iam_mfa_credential", "id", "secret_enc"),
            new Column("iam_account", "id", "phone_enc"),
            new Column("iam_account", "id", "email_enc"));

    private final JdbcTemplate jdbc;
    private final FieldCipher cipher;
    private volatile boolean allCurrent;

    public FieldKeyRotation(JdbcTemplate jdbc, FieldCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    @Scheduled(initialDelay = 120_000, fixedDelay = 600_000)
    public void scheduled() {
        try {
            SystemContext.run(this::runOnce);
        } catch (RuntimeException e) {
            log.warn("field key re-encryption failed: {}", e.toString());
        }
    }

    /** 处理所有列，直到没有旧密文；返回本次重新加密的数量。 */
    public int runOnce() {
        int total = 0;
        int remaining = 0;
        for (Column c : COLUMNS) {
            int[] r;
            do {
                r = batch(c);
                total += r[1];
            } while (r[0] == BATCH && r[1] > 0);
            remaining += stale(c);
        }
        if (total > 0) {
            log.info("field keys: re-encrypted {} value(s), {} remaining", total, remaining);
        }
        if (remaining == 0 && !allCurrent) {
            log.info("field keys: all current");
        }
        allCurrent = remaining == 0;
        return total;
    }

    /** @return {选中的行数, 更新的行数} */
    private int[] batch(Column c) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT " + c.id() + " AS id, " + c.column() + " AS v FROM "
                + c.table() + " WHERE " + c.column() + " IS NOT NULL AND get_byte(" + c.column() + ", 0) <> ? LIMIT "
                + BATCH, cipher.currentKeyId());
        int n = 0;
        for (Map<String, Object> r : rows) {
            byte[] old = (byte[]) r.get("v");
            byte[] fresh = cipher.encrypt(cipher.decrypt(old));
            n += jdbc.update("UPDATE " + c.table() + " SET " + c.column() + " = ? WHERE " + c.id() + " = ? AND "
                    + c.column() + " = ?", fresh, r.get("id"), old);
        }
        return new int[]{rows.size(), n};
    }

    private int stale(Column c) {
        Integer n = jdbc.queryForObject("SELECT count(*) FROM " + c.table() + " WHERE " + c.column()
                + " IS NOT NULL AND get_byte(" + c.column() + ", 0) <> ?", Integer.class, cipher.currentKeyId());
        return n == null ? 0 : n;
    }
}
