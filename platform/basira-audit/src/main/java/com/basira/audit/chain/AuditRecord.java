package com.basira.audit.chain;

import com.basira.audit.support.Sql;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一条审计记录（表 {@code au_record} 的一行）。时间截断到微秒（与 PostgreSQL 精度一致），
 * 参与哈希的内容即 {@link #content()}，校验时从数据库中的列重新计算。
 */
public record AuditRecord(int chainId, long seq, String auditId, Instant occurredAt, Instant receivedAt, String service,
                          String producerInstance, long producerSeq, String traceId, String actorType, String actorId,
                          String actorOrgId, List<String> actorRoles, String actorAdminType, String clientIp,
                          String userAgent, String delegationGrantId, String orgId, String action, String objectType,
                          String objectId, String outcome, String level, String reason, String changes, String prevHash,
                          String hash) {

    public static final String GENESIS = "0".repeat(64);

    public static Instant micros(Instant i) {
        return i == null ? null : i.truncatedTo(ChronoUnit.MICROS);
    }

    public Map<String, Object> content() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("audit_id", auditId);
        m.put("occurred_at", occurredAt.toString());
        m.put("received_at", receivedAt.toString());
        m.put("service", service);
        m.put("producer_instance", producerInstance);
        m.put("producer_seq", producerSeq);
        m.put("trace_id", traceId);
        m.put("actor_type", actorType);
        m.put("actor_id", actorId);
        m.put("actor_org_id", actorOrgId);
        m.put("actor_roles", actorRoles);
        m.put("actor_admin_type", actorAdminType);
        m.put("client_ip", clientIp);
        m.put("user_agent", userAgent);
        m.put("delegation_grant_id", delegationGrantId);
        m.put("org_id", orgId);
        m.put("action", action);
        m.put("object_type", objectType);
        m.put("object_id", objectId);
        m.put("outcome", outcome);
        m.put("level", level);
        m.put("reason", reason);
        m.put("changes", changes);
        return m;
    }

    public AuditRecord chained(int chain, long sequence, String prev, String h) {
        return new AuditRecord(chain, sequence, auditId, occurredAt, receivedAt, service, producerInstance, producerSeq,
                traceId, actorType, actorId, actorOrgId, actorRoles, actorAdminType, clientIp, userAgent, delegationGrantId,
                orgId, action, objectType, objectId, outcome, level, reason, changes, prev, h);
    }

    public static AuditRecord row(ResultSet rs) throws SQLException {
        return new AuditRecord(rs.getInt("chain_id"), rs.getLong("seq"), rs.getString("audit_id"),
                Sql.instant(rs, "occurred_at"), Sql.instant(rs, "received_at"), rs.getString("service"),
                rs.getString("producer_instance"), rs.getLong("producer_seq"), rs.getString("trace_id"),
                rs.getString("actor_type"), rs.getString("actor_id"), rs.getString("actor_org_id"),
                Sql.strings(rs, "actor_roles"), rs.getString("actor_admin_type"), rs.getString("client_ip"),
                rs.getString("user_agent"), rs.getString("delegation_grant_id"), rs.getString("org_id"),
                rs.getString("action"), rs.getString("object_type"), rs.getString("object_id"), rs.getString("outcome"),
                rs.getString("level"), rs.getString("reason"), rs.getString("changes"), rs.getString("prev_hash"),
                rs.getString("hash"));
    }

    public Map<String, Object> view(boolean withHash) {
        Map<String, Object> m = new LinkedHashMap<>(content());
        if (withHash) {
            m.put("chain_id", chainId);
            m.put("seq", seq);
            m.put("prev_hash", prevHash);
            m.put("hash", hash);
        }
        return m;
    }
}
