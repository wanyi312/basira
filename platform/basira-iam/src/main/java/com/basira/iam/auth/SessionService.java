package com.basira.iam.auth;

import com.basira.iam.config.SecurityPolicyStore;
import com.basira.sdk.core.crypto.Digests;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.event.EventPublisher;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 会话与 refresh token。refresh token 每次使用都轮换；旧 token 再次出现视为被盗用，立即注销整个会话。
 * 注销时写 Redis 黑名单（{@code iam:revoked-sid:<sid>}，其他服务据此拒绝令牌）并发出 {@code iam.session.revoked}。
 */
@Service
public class SessionService {

    public static final String TOPIC = "iam.events";
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Session(String id, String accountId, String delegationId, Instant createdAt, Instant lastActiveAt,
                          Instant expiresAt) {
    }

    public record Issued(Session session, String refreshToken) {
    }

    private final JdbcTemplate jdbc;
    private final SecurityPolicyStore policies;
    private final EventPublisher events;
    private final ObjectProvider<StringRedisTemplate> redis;
    private final Clock clock;

    public SessionService(JdbcTemplate jdbc, SecurityPolicyStore policies, EventPublisher events,
                          ObjectProvider<StringRedisTemplate> redis, Clock clock) {
        this.jdbc = jdbc;
        this.policies = policies;
        this.events = events;
        this.redis = redis;
        this.clock = clock;
    }

    @Transactional
    public Issued create(String accountId, boolean admin, String delegationId, String ip, String userAgent) {
        var policy = policies.session();
        int max = admin ? policy.adminMaxSessions() : policy.userMaxSessions();
        // 超过并发会话数时注销最早的会话（普通会话和代管会话分别计数）
        List<String> active = jdbc.queryForList("""
                SELECT id FROM iam_session WHERE account_id = ? AND revoked_at IS NULL AND expires_at > now()
                  AND (delegation_id IS NULL) = (?::text IS NULL)
                ORDER BY created_at DESC""", String.class, accountId, delegationId);
        for (int i = max - 1; i < active.size(); i++) {
            revoke(active.get(i), "SESSION_LIMIT");
        }
        Instant now = clock.instant();
        String sid = Ids.next("SES");
        String refresh = newSecret();
        Instant expires = now.plus(policy.absolute());
        jdbc.update("""
                INSERT INTO iam_session (id, account_id, refresh_token_hash, client_ip, user_agent, delegation_id,
                  created_at, last_active_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                sid, accountId, Digests.sha256Hex(refresh), ip, truncate(userAgent, 256), delegationId,
                Timestamp.from(now), Timestamp.from(now), Timestamp.from(expires));
        return new Issued(new Session(sid, accountId, delegationId, now, now, expires), refresh);
    }

    /**
     * 不可刷新的会话（代管）：不保存可用的 refresh token 哈希（随机值的哈希，原值不返回、不保存），
     * 会话在 {@code endAt} 结束，与 access token 同时到期。
     */
    public Session createWithoutRefresh(String accountId, String delegationId, String ip, String userAgent, Instant endAt) {
        Issued s = create(accountId, true, delegationId, ip, userAgent);
        Instant end = endAt.isBefore(s.session().expiresAt()) ? endAt : s.session().expiresAt();
        jdbc.update("UPDATE iam_session SET refresh_token_hash = ?, expires_at = ? WHERE id = ?",
                Digests.sha256Hex(newSecret()), Timestamp.from(end), s.session().id());
        Session x = s.session();
        return new Session(x.id(), x.accountId(), x.delegationId(), x.createdAt(), x.lastActiveAt(), end);
    }

    /**
     * 用 refresh token 换新的 refresh token。
     *
     * @return 空表示 token 无效、会话已注销、空闲或绝对超时
     */
    @Transactional(noRollbackFor = RuntimeException.class)
    public Optional<Issued> rotate(String refreshToken) {
        String hash = Digests.sha256Hex(refreshToken);
        var policy = policies.session();
        Instant now = clock.instant();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT id, account_id, delegation_id, created_at, last_active_at, expires_at, revoked_at,
                       refresh_token_hash = ? AS current
                FROM iam_session WHERE refresh_token_hash = ? OR prev_refresh_hash = ? FOR UPDATE""", hash, hash, hash);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Map<String, Object> r = rows.get(0);
        String sid = (String) r.get("id");
        if (r.get("revoked_at") != null) {
            return Optional.empty();
        }
        if (!Boolean.TRUE.equals(r.get("current"))) {
            revoke(sid, "REFRESH_REUSE");
            return Optional.empty();
        }
        // 代管会话不发 refresh token（到期后重新进入）；万一库里有可用的哈希，也不允许刷新
        if (r.get("delegation_id") != null) {
            revoke(sid, "DELEGATION_NO_REFRESH");
            return Optional.empty();
        }
        Instant lastActive = ((Timestamp) r.get("last_active_at")).toInstant();
        Instant expires = ((Timestamp) r.get("expires_at")).toInstant();
        if (!expires.isAfter(now)) {
            revoke(sid, "EXPIRED");
            return Optional.empty();
        }
        if (lastActive.plus(policy.idle()).isBefore(now)) {
            revoke(sid, "IDLE_TIMEOUT");
            return Optional.empty();
        }
        String next = newSecret();
        jdbc.update("""
                UPDATE iam_session SET prev_refresh_hash = refresh_token_hash, refresh_token_hash = ?, last_active_at = ?
                WHERE id = ?""", Digests.sha256Hex(next), Timestamp.from(now), sid);
        return Optional.of(new Issued(new Session(sid, (String) r.get("account_id"), (String) r.get("delegation_id"),
                ((Timestamp) r.get("created_at")).toInstant(), now, expires), next));
    }

    @Transactional
    public boolean revoke(String sessionId, String reason) {
        List<String> acc = jdbc.queryForList("""
                UPDATE iam_session SET revoked_at = ?, revoked_reason = ? WHERE id = ? AND revoked_at IS NULL
                RETURNING account_id""", String.class, Timestamp.from(clock.instant()), reason, sessionId);
        if (acc.isEmpty()) {
            return false;
        }
        StringRedisTemplate r = redis.getIfAvailable();
        if (r != null) {
            r.opsForValue().set("iam:revoked-sid:" + sessionId, reason, policies.session().absolute());
        }
        events.publish(TOPIC, acc.get(0), "iam.session.revoked",
                Map.of("session_id", sessionId, "account_id", acc.get(0), "reason", reason));
        return true;
    }

    @Transactional
    public int revokeAll(String accountId, String reason) {
        int n = 0;
        for (String sid : jdbc.queryForList("SELECT id FROM iam_session WHERE account_id = ? AND revoked_at IS NULL",
                String.class, accountId)) {
            n += revoke(sid, reason) ? 1 : 0;
        }
        return n;
    }

    /** 注销本账号除 {@code keepSessionId} 以外的会话（改密码、改绑双因素后让其他设备重新登录）。 */
    @Transactional
    public int revokeOthers(String accountId, String keepSessionId, String reason) {
        int n = 0;
        for (String sid : jdbc.queryForList("""
                SELECT id FROM iam_session WHERE account_id = ? AND revoked_at IS NULL AND id <> coalesce(?, '')""",
                String.class, accountId, keepSessionId)) {
            n += revoke(sid, reason) ? 1 : 0;
        }
        return n;
    }

    /**
     * 注销所有有效会话（可限定组织），{@code keepSessionId} 除外。用于 Redis 数据丢失后：黑名单可能已丢失，
     * 让所有人重新登录；每个会话重新写入黑名单。
     */
    @Transactional
    public int revokeEverything(String orgId, String keepSessionId, String reason) {
        int n = 0;
        for (String sid : jdbc.queryForList("""
                SELECT s.id FROM iam_session s JOIN iam_account a ON a.id = s.account_id
                WHERE s.revoked_at IS NULL AND s.expires_at > now() AND s.id <> coalesce(?, '')
                  AND (?::text IS NULL OR a.org_id = ?)""", String.class, keepSessionId, orgId, orgId)) {
            n += revoke(sid, reason) ? 1 : 0;
        }
        return n;
    }

    static String newSecret() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static String truncate(String s, int n) {
        return s == null || s.length() <= n ? s : s.substring(0, n);
    }
}
