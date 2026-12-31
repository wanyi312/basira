package com.basira.sdk.audit;

import com.basira.sdk.context.MessageHeaders;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 审计事件统一经 outbox 投递到主题 {@code audit.events}（按服务名分区）。
 * <ul>
 *   <li>敏感事件写入当前事务：业务回滚，审计也回滚（因为操作没有发生）。</li>
 *   <li>普通事件、失败事件、拒绝事件写入独立的新事务：不受业务回滚影响。</li>
 * </ul>
 * 与设计文档的差异：普通事件也走 outbox（而不是直接发 Kafka + 本地磁盘缓冲），实现更简单、可靠性更高，代价是每条审计多一次数据库写入。
 */
public class OutboxAuditSink implements AuditSink {

    public static final String TOPIC = "audit.events";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate independentTx;
    private final ObjectMapper json;

    /** 本服务的审计签名密钥（环境变量 AUDIT_SIGNING_KEY，评审 Z18）；为空时不签名。 */
    private String signingKey;

    public OutboxAuditSink(JdbcTemplate jdbc, TransactionTemplate txTemplate, ObjectMapper json) {
        this.jdbc = jdbc;
        this.independentTx = new TransactionTemplate(txTemplate.getTransactionManager());
        this.independentTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.json = json;
    }

    public OutboxAuditSink signingKey(String key) {
        this.signingKey = key;
        return this;
    }

    @Override
    public void sendAsync(AuditEvent event) {
        independentTx.executeWithoutResult(s -> insert(event));
    }

    @Override
    public void sendInTransaction(AuditEvent event) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Sensitive audit requires an active transaction: " + event.action());
        }
        insert(event);
    }

    private void insert(AuditEvent e) {
        try {
            Map<String, String> headers = Map.of(MessageHeaders.EVENT_ID, e.auditId(), MessageHeaders.ORG_ID, e.orgId(),
                    MessageHeaders.TRACE_ID, e.traceId() == null ? "" : e.traceId());
            jdbc.update("""
                    INSERT INTO sdk_outbox (event_id, topic, msg_key, headers, payload, status, next_attempt_at, created_at)
                    VALUES (?, ?, ?, ?::jsonb, ?::jsonb, 'PENDING', ?, ?)""",
                    e.auditId(), TOPIC, e.service(), json.writeValueAsString(headers),
                    com.basira.sdk.core.audit.AuditSignature.sign(json.writeValueAsString(e), signingKey),
                    Timestamp.from(e.occurredAt()), Timestamp.from(e.occurredAt()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
