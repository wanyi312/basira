package com.basira.iam.delegation;

import com.basira.iam.account.Account;
import com.basira.iam.account.AccountRepository;
import com.basira.iam.auth.AuthService;
import com.basira.iam.auth.SessionService;
import com.basira.iam.auth.TokenService;
import com.basira.iam.domain.DelegationStatus;
import com.basira.iam.domain.IamErrors;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 代管访问：系统管理员申请 → 安全管理员审核 → 目标组织的组织管理员同意 → 生效（限时、默认只读、限定资源）。
 * 生效后申请人换取代管令牌（独立会话）；撤销或到期时代管会话全部注销。
 */
@Service
public class DelegationService implements AuthService.DelegationClaims {

    public record Grant(String id, String requesterId, String targetOrgId, String reason, List<String> resources,
                        boolean readOnly, int durationMinutes, DelegationStatus status, Instant expiresAt) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AccountRepository accounts;
    private final SessionService sessions;
    private final TokenService tokens;
    private final EventPublisher events;
    private final Clock clock;

    public DelegationService(JdbcTemplate jdbc, ObjectMapper json, AccountRepository accounts, SessionService sessions,
                             TokenService tokens, EventPublisher events, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.accounts = accounts;
        this.sessions = sessions;
        this.tokens = tokens;
        this.events = events;
        this.clock = clock;
    }

    @Transactional
    public Grant request(BasiraContext actor, String targetOrgId, String reason, List<String> resources, boolean readOnly,
                         int durationMinutes) {
        if (reason == null || reason.isBlank() || resources == null || resources.isEmpty()) {
            throw new BasiraException(com.basira.sdk.core.error.SdkErrors.VALIDATION, Msg.of("iam.delegation.reason_scope_required"));
        }
        String id = Ids.next("DLG");
        jdbc.update("""
                INSERT INTO iam_delegated_access (id, requester_id, target_org_id, reason, scope, read_only,
                  duration_minutes, status) VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, 'PENDING_SECURITY')""",
                id, actor.actorId(), targetOrgId, reason, toJson(Map.of("resources", resources)), readOnly,
                durationMinutes);
        events.publish("iam.events", id, "iam.delegation.requested", Map.of("grant_id", id, "target_org_id", targetOrgId));
        return get(id);
    }

    /** 安全管理员审核。 */
    @Transactional
    public Grant review(BasiraContext actor, String id, boolean approve) {
        Grant g = lock(id);
        if (g.requesterId().equals(actor.actorId())) {
            throw new BasiraException(IamErrors.SOD_VIOLATION, Msg.of("iam.delegation.self_review"));
        }
        move(g, approve ? DelegationStatus.PENDING_ORG : DelegationStatus.REJECTED);
        jdbc.update("UPDATE iam_delegated_access SET security_reviewer_id = ?, security_reviewed_at = ? WHERE id = ?",
                actor.actorId(), now(), id);
        return get(id);
    }

    /** 目标组织的组织管理员同意或拒绝；同意后立即生效。 */
    @Transactional
    public Grant orgDecision(BasiraContext actor, String id, boolean approve) {
        Grant g = lock(id);
        if (!g.targetOrgId().equals(actor.orgId()) || actor.isDelegated()) {
            throw new BasiraException(IamErrors.OUT_OF_ORG);
        }
        move(g, approve ? DelegationStatus.ACTIVE : DelegationStatus.REJECTED);
        jdbc.update("UPDATE iam_delegated_access SET org_approver_id = ?, org_approved_at = ? WHERE id = ?",
                actor.actorId(), now(), id);
        if (approve) {
            Instant start = clock.instant();
            jdbc.update("UPDATE iam_delegated_access SET starts_at = ?, expires_at = ? WHERE id = ?",
                    Timestamp.from(start), Timestamp.from(start.plusSeconds(g.durationMinutes() * 60L)), id);
            events.publish("iam.events", id, "iam.delegation.activated",
                    Map.of("grant_id", id, "target_org_id", g.targetOrgId(), "requester_id", g.requesterId()));
        }
        return get(id);
    }

    /** 申请人撤回（未生效时）或安全管理员、目标组织管理员撤销（生效后）。 */
    @Transactional
    public Grant end(BasiraContext actor, String id) {
        Grant g = lock(id);
        boolean requester = g.requesterId().equals(actor.actorId());
        boolean targetAdmin = g.targetOrgId().equals(actor.orgId()) && actor.hasPermission("iam.delegation:approve");
        boolean secAdmin = actor.hasPermission("iam.delegation:review");
        if (g.status() == DelegationStatus.ACTIVE && (targetAdmin || secAdmin)) {
            move(g, DelegationStatus.REVOKED);
        } else if (requester && g.status() != DelegationStatus.ACTIVE) {
            move(g, DelegationStatus.CANCELLED);
        } else {
            throw new BasiraException(IamErrors.BAD_STATE);
        }
        jdbc.update("UPDATE iam_delegated_access SET ended_by = ?, ended_at = ? WHERE id = ?", actor.actorId(), now(), id);
        revokeSessions(id, "DELEGATION_REVOKED");
        return get(id);
    }

    /** 申请人换取代管令牌：新建一个绑定该授权的会话。 */
    @Transactional
    public AuthService.Tokens enter(BasiraContext actor, String id, String ip, String userAgent) {
        TokenService.DelegationClaim claim = find(id, actor.actorId())
                .orElseThrow(() -> new BasiraException(IamErrors.DELEGATION_INACTIVE));
        Account a = accounts.findById(actor.actorId()).orElseThrow();
        // 代管会话不发 refresh token（2026-12-16 决定）：会话与 access token 同时到期，到期后重新进入。
        // 会话 ID 要写进令牌，先按令牌有效期预估结束时间建会话，再签发令牌。
        Instant end = clock.instant().plus(tokens.accessTtl());
        if (claim.expiresAt().isBefore(end)) {
            end = claim.expiresAt();
        }
        SessionService.Session s = sessions.createWithoutRefresh(a.id(), id, ip, userAgent, end);
        var at = tokens.userToken(a, accounts.roleIds(a.id()), s.id(), claim);
        Instant accessEnd = at.expiresAt().isBefore(s.expiresAt()) ? at.expiresAt() : s.expiresAt();
        return new AuthService.Tokens(at.token(), accessEnd, null, s.expiresAt());
    }

    @Override
    public Optional<TokenService.DelegationClaim> find(String grantId, String requesterId) {
        Grant g = get(grantId);
        if (!g.requesterId().equals(requesterId) || g.status() != DelegationStatus.ACTIVE
                || g.expiresAt() == null || !g.expiresAt().isAfter(clock.instant())) {
            return Optional.empty();
        }
        return Optional.of(new TokenService.DelegationClaim(g.id(), g.targetOrgId(), g.readOnly(), g.resources(), List.of(),
                g.expiresAt()));
    }

    /** 每分钟把到期的授权标记为 EXPIRED 并注销代管会话。 */
    @Scheduled(fixedDelay = 60_000)
    public void scheduledExpire() {
        com.basira.iam.config.SystemContext.run(self()::expire);
    }

    private DelegationService self;

    @org.springframework.beans.factory.annotation.Autowired
    void setSelf(@org.springframework.context.annotation.Lazy DelegationService self) {
        this.self = self;
    }

    private DelegationService self() {
        return self;
    }

    @Transactional
    public void expire() {
        for (String id : jdbc.queryForList("""
                UPDATE iam_delegated_access SET status = 'EXPIRED', ended_at = expires_at, version = version + 1
                WHERE status = 'ACTIVE' AND expires_at <= ? RETURNING id""", String.class, now())) {
            revokeSessions(id, "DELEGATION_EXPIRED");
            events.publish("iam.events", id, "iam.delegation.ended", Map.of("grant_id", id, "reason", "EXPIRED"));
        }
    }

    /**
     * 管理台列表：安全管理员看全部，组织管理员看申请进入本组织的，其他人（系统管理员）看自己发起的。最近 200 条。
     */
    public List<Map<String, Object>> list(BasiraContext actor) {
        String where;
        Object[] args;
        if (actor.hasPermission("iam.delegation:review")) {
            where = "true";
            args = new Object[0];
        } else if (actor.hasPermission("iam.delegation:approve")) {
            where = "d.target_org_id = ?";
            args = new Object[] {actor.orgId()};
        } else if (actor.hasPermission("iam.delegation:request")) {
            where = "d.requester_id = ?";
            args = new Object[] {actor.actorId()};
        } else {
            throw new BasiraException(com.basira.sdk.core.error.SdkErrors.PERMISSION_DENIED);
        }
        return jdbc.queryForList("""
                SELECT d.id, d.requester_id, a.display_name AS requester_name, d.target_org_id, o.name AS target_org_name,
                       d.reason, d.scope::text AS scope, d.read_only, d.duration_minutes, d.status, d.security_reviewer_id,
                       d.security_reviewed_at, d.org_approver_id, d.org_approved_at, d.starts_at, d.expires_at, d.ended_at,
                       d.created_at
                FROM iam_delegated_access d
                LEFT JOIN iam_account a ON a.id = d.requester_id
                LEFT JOIN iam_org o ON o.id = d.target_org_id
                WHERE\s""" + where + " ORDER BY d.created_at DESC LIMIT 200", args);
    }

    public Grant get(String id) {
        return jdbc.query("""
                SELECT id, requester_id, target_org_id, reason, scope::text, read_only, duration_minutes, status, expires_at
                FROM iam_delegated_access WHERE id = ?""", (rs, i) -> new Grant(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getString(4), resources(rs.getString(5)), rs.getBoolean(6), rs.getInt(7),
                DelegationStatus.valueOf(rs.getString(8)),
                rs.getTimestamp(9) == null ? null : rs.getTimestamp(9).toInstant()), id)
                .stream().findFirst().orElseThrow(() -> new BasiraException(IamErrors.NOT_FOUND));
    }

    private Grant lock(String id) {
        jdbc.queryForList("SELECT id FROM iam_delegated_access WHERE id = ? FOR UPDATE", String.class, id);
        return get(id);
    }

    private void move(Grant g, DelegationStatus next) {
        if (!g.status().canMoveTo(next)) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.delegation.bad_status", g.status()));
        }
        jdbc.update("UPDATE iam_delegated_access SET status = ?, version = version + 1 WHERE id = ?", next.name(), g.id());
    }

    private void revokeSessions(String grantId, String reason) {
        for (String sid : jdbc.queryForList(
                "SELECT id FROM iam_session WHERE delegation_id = ? AND revoked_at IS NULL", String.class, grantId)) {
            sessions.revoke(sid, reason);
        }
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> resources(String scopeJson) {
        try {
            return List.of(json.readValue(scopeJson, Scope.class).resources());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    record Scope(String[] resources) {
    }
}
