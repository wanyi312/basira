package com.basira.sdk.audit;

/**
 * 审计事件的去向。
 * <ul>
 *   <li>普通事件：{@link #sendAsync}，发往 Kafka；失败写本地磁盘缓冲，恢复后补发，不影响业务。</li>
 *   <li>敏感事件：{@link #sendInTransaction}，写入 outbox，与业务同一事务，业务成功则审计一定送达。</li>
 * </ul>
 */
public interface AuditSink {

    void sendAsync(AuditEvent event);

    void sendInTransaction(AuditEvent event);
}
