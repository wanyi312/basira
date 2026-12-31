package com.basira.iam.account;

import com.basira.iam.domain.IamErrors;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 管理员凭据重置的双人控制（评审 Z05、阶段 0 第 0-5 项）：
 * 安全管理员申请（必须写原因）→ 另一人确认（系统管理员或安全审计员，不能是申请人或被重置人）
 * → 申请人执行，新的一次性密码只返回这一次，不保存。
 * 申请 24 小时内未确认、确认后 1 小时内未执行即失效。
 */
@Service
public class CredentialResetService {

    static final Duration PENDING_TTL = Duration.ofHours(24);
    static final Duration APPROVED_TTL = Duration.ofHours(1);

    public record Request(String id, String accountId, String requestedBy, String status, Instant expiresAt) {
    }

    private final JdbcTemplate jdbc;
    private final AccountAdminService accounts;
    private final EventPublisher events;
    private final Clock clock;

    public CredentialResetService(JdbcTemplate jdbc, AccountAdminService accounts, EventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.accounts = accounts;
        this.events = events;
        this.clock = clock;
    }

    @Transactional
    public Map<String, Object> request(BasiraContext actor, String accountId, String reason) {
        if (reason == null || reason.isBlank()) {
            throw new BasiraException(SdkErrors.VALIDATION, Msg.of("iam.reset.reason_required"));
        }
        Account a = accounts.requireAdminTarget(accountId);
        if (actor.actorId().equals(accountId)) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.sod.self"));
        }
        if ("DISABLED".equals(a.status())) {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
        expireStale();
        String id = Ids.next("CRR");
        try {
            jdbc.update("""
                    INSERT INTO iam_credential_reset (id, account_id, requested_by, reason, status, expires_at)
                    VALUES (?, ?, ?, ?, 'PENDING', ?)""",
                    id, accountId, actor.actorId(), reason.strip(), Timestamp.from(now().plus(PENDING_TTL)));
        } catch (DuplicateKeyException e) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.reset.open_exists"));
        }
        events.publish("iam.events", id, "iam.credential-reset.requested",
                Map.of("request_id", id, "account_id", accountId, "requester_id", actor.actorId()));
        return view(id);
    }

    /** 确认或拒绝：确认人不能是申请人，也不能是被重置的账号。 */
    @Transactional
    public Map<String, Object> decide(BasiraContext actor, String id, boolean approve) {
        Request r = lock(id);
        open(r, "PENDING");
        if (actor.actorId().equals(r.requestedBy()) || actor.actorId().equals(r.accountId())) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.reset.second_person"));
        }
        jdbc.update("""
                UPDATE iam_credential_reset SET status = ?, decided_by = ?, decided_at = ?, expires_at = ?
                WHERE id = ?""",
                approve ? "APPROVED" : "REJECTED", actor.actorId(), Timestamp.from(now()),
                Timestamp.from(approve ? now().plus(APPROVED_TTL) : r.expiresAt()), id);
        events.publish("iam.events", id, "iam.credential-reset.decided",
                Map.of("request_id", id, "account_id", r.accountId(), "requester_id", r.requestedBy(), "approved", approve));
        return view(id);
    }

    /** 申请人执行已确认的申请：重置密码和双因素，返回一次性密码（只显示这一次）。 */
    @Transactional
    public String execute(BasiraContext actor, String id) {
        Request r = lock(id);
        requester(actor, r);
        open(r, "APPROVED");
        String initial = accounts.resetAdminCredentials(actor, r.accountId());
        jdbc.update("UPDATE iam_credential_reset SET status = 'DONE', done_at = ? WHERE id = ?", Timestamp.from(now()), id);
        return initial;
    }

    /** 申请人撤回未执行的申请。 */
    @Transactional
    public Map<String, Object> cancel(BasiraContext actor, String id) {
        Request r = lock(id);
        requester(actor, r);
        if (!r.status().equals("PENDING") && !r.status().equals("APPROVED")) {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
        jdbc.update("UPDATE iam_credential_reset SET status = 'CANCELLED', decided_at = COALESCE(decided_at, ?) WHERE id = ?",
                Timestamp.from(now()), id);
        return view(id);
    }

    /** 最近 30 天的申请，进行中的在前。 */
    @Transactional
    public List<Map<String, Object>> list() {
        expireStale();
        return jdbc.queryForList("""
                SELECT r.id, r.account_id, a.employee_no, a.display_name, a.org_id, r.requested_by,
                       q.employee_no || ' ' || q.display_name AS requester_name, r.reason, r.status,
                       r.decided_by, d.employee_no || ' ' || d.display_name AS decider_name, r.decided_at,
                       r.done_at, r.expires_at, r.created_at
                FROM iam_credential_reset r
                JOIN iam_account a ON a.id = r.account_id
                JOIN iam_account q ON q.id = r.requested_by
                LEFT JOIN iam_account d ON d.id = r.decided_by
                WHERE r.created_at > now() - interval '30 days'
                ORDER BY (r.status IN ('PENDING', 'APPROVED')) DESC, r.created_at DESC""");
    }

    // ---------------------------------------------------------------

    private Map<String, Object> view(String id) {
        return jdbc.queryForMap("""
                SELECT id, account_id, requested_by, reason, status, decided_by, decided_at, done_at, expires_at, created_at
                FROM iam_credential_reset WHERE id = ?""", id);
    }

    private Request lock(String id) {
        List<Request> rs = jdbc.query("""
                SELECT id, account_id, requested_by, status, expires_at FROM iam_credential_reset WHERE id = ? FOR UPDATE""",
                (rs1, i) -> new Request(rs1.getString(1), rs1.getString(2), rs1.getString(3), rs1.getString(4),
                        rs1.getTimestamp(5).toInstant()), id);
        if (rs.isEmpty()) {
            throw new BasiraException(IamErrors.NOT_FOUND);
        }
        return rs.get(0);
    }

    private void open(Request r, String expected) {
        if (!r.status().equals(expected)) {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
        if (!r.expiresAt().isAfter(now())) {
            jdbc.update("UPDATE iam_credential_reset SET status = 'EXPIRED' WHERE id = ?", r.id());
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.reset.expired"));
        }
    }

    private static void requester(BasiraContext actor, Request r) {
        if (!actor.actorId().equals(r.requestedBy())) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.reset.requester_only"));
        }
    }

    private void expireStale() {
        jdbc.update("UPDATE iam_credential_reset SET status = 'EXPIRED' WHERE status IN ('PENDING', 'APPROVED') AND expires_at <= ?",
                Timestamp.from(now()));
    }

    private Instant now() {
        return clock.instant();
    }
}
