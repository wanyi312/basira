package com.basira.iam.auth;

import com.basira.iam.config.IamProperties;
import com.basira.iam.domain.IamErrors;
import com.basira.sdk.core.crypto.Digests;
import com.basira.sdk.core.error.BasiraException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 登录中间步骤的一次性票据（5 分钟有效）。库中只存哈希。 */
@Service
public class LoginTicketService {

    public enum Purpose { MFA_VERIFY, MFA_ENROLL, PASSWORD_CHANGE }

    private final JdbcTemplate jdbc;
    private final IamProperties props;
    private final Clock clock;

    public LoginTicketService(JdbcTemplate jdbc, IamProperties props, Clock clock) {
        this.jdbc = jdbc;
        this.props = props;
        this.clock = clock;
    }

    public String issue(String accountId, Purpose purpose) {
        String raw = SessionService.newSecret();
        jdbc.update("INSERT INTO iam_login_ticket (token_hash, account_id, purpose, expires_at) VALUES (?, ?, ?, ?)",
                Digests.sha256Hex(raw), accountId, purpose.name(), Timestamp.from(clock.instant().plus(props.ticketTtl())));
        return raw;
    }

    /** 校验票据但不作废（例如动态口令输错时允许在有效期内重试）。 */
    public String peek(String raw, Purpose purpose) {
        List<String> r = jdbc.queryForList("""
                SELECT account_id FROM iam_login_ticket
                WHERE token_hash = ? AND purpose = ? AND used_at IS NULL AND expires_at > ?""",
                String.class, Digests.sha256Hex(raw == null ? "" : raw), purpose.name(), Timestamp.from(clock.instant()));
        if (r.isEmpty()) {
            throw new BasiraException(IamErrors.BAD_TICKET);
        }
        return r.get(0);
    }

    /** 作废票据；并发重复使用时只有一次成功。 */
    public String consume(String raw, Purpose purpose) {
        List<String> r = jdbc.queryForList("""
                UPDATE iam_login_ticket SET used_at = ?
                WHERE token_hash = ? AND purpose = ? AND used_at IS NULL AND expires_at > ? RETURNING account_id""",
                String.class, Timestamp.from(clock.instant()), Digests.sha256Hex(raw == null ? "" : raw), purpose.name(),
                Timestamp.from(clock.instant()));
        if (r.isEmpty()) {
            throw new BasiraException(IamErrors.BAD_TICKET);
        }
        return r.get(0);
    }
}
