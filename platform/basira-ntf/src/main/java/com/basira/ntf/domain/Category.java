package com.basira.ntf.domain;

import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;

/**
 * 消息类型（《通知交付服务详细设计》1.1）。{@code closable} 表示用户可以关闭推送；
 * 不可关闭的类型和 CRITICAL 级别的消息不受用户偏好影响。
 */
public enum Category {
    APPROVAL_TODO(Level.NORMAL, false),
    APPROVAL_OVERDUE(Level.IMPORTANT, false),
    APPROVAL_APPROVED(Level.NORMAL, true),
    APPROVAL_REJECTED(Level.NORMAL, true),
    /** 审批已通过，但通过后的动作（提升、合并、拆分……）没有执行成功（评审 Z26，通知提交人和审批人）。 */
    APPROVAL_EFFECT_FAILED(Level.IMPORTANT, false),
    ALERT_NEW(Level.NORMAL, true),
    ALERT_SLA(Level.IMPORTANT, false),
    /** 告警升级给本人或本人所在角色（评审 Z51：升级必须送达接手人，不可关闭）。 */
    ALERT_ESCALATED(Level.IMPORTANT, false),
    /** 已关闭的告警被重新打开（通知原处理人和审核员）。 */
    ALERT_REOPENED(Level.IMPORTANT, false),
    /** 本人处理中的告警被他人接手。 */
    ALERT_TAKEN_OVER(Level.NORMAL, false),
    REPORT_PUBLISHED(Level.NORMAL, false),
    REPORT_REVOKED(Level.IMPORTANT, false),
    ASSESSMENT_BASIS_CHANGED(Level.NORMAL, true),
    ASSESSMENT_EXPIRING(Level.NORMAL, true),
    ASSESSMENT_EXPIRED(Level.NORMAL, true),
    TASK_DONE(Level.NORMAL, true),
    TASK_PARTIAL(Level.NORMAL, true),
    TASK_FAILED(Level.NORMAL, true),
    UPLOAD_REJECTED(Level.NORMAL, false),
    DELEGATION_REQUESTED(Level.IMPORTANT, false),
    DELEGATION_ACTIVATED(Level.IMPORTANT, false),
    DELEGATION_ENDED(Level.IMPORTANT, false),
    MFA_RESET(Level.IMPORTANT, false),
    CREDENTIAL_RESET_REQUESTED(Level.IMPORTANT, false),
    CREDENTIAL_RESET_DECIDED(Level.IMPORTANT, false),
    PASSWORD_RESET(Level.IMPORTANT, false),
    SOURCE_HEALTH(Level.NORMAL, true),
    SOURCE_LIMIT(Level.IMPORTANT, true),
    MODEL_HEALTH(Level.IMPORTANT, true),
    QUOTA_EXHAUSTED(Level.IMPORTANT, true),
    MODEL_BACKLOG(Level.IMPORTANT, true),
    SECURITY_ALERT(Level.IMPORTANT, false),
    OPS_ALERT(Level.IMPORTANT, false),
    /** 审批没有合格的审批人、转给组织管理员（评审 Z28，通知平台安全管理员）。 */
    APPROVAL_FALLBACK(Level.IMPORTANT, false),
    /** 本组织的审批流程被修改（通知组织管理员和审核员）。 */
    PROCESS_CHANGED(Level.NORMAL, false),
    /** 素材升密后发现之前已交给最高密级更低的提供方处理（评审 Z04、Z17：按安全事件处置，通知平台安全管理员）。 */
    CLASSIFICATION_EXPOSURE(Level.IMPORTANT, false),
    GRANT_RECEIVED(Level.IMPORTANT, false),
    GRANT_ASSIGNED(Level.NORMAL, false),
    GRANT_REVOKED(Level.IMPORTANT, false),
    PUBLIC_ISSUE(Level.NORMAL, true);

    private final Level defaultLevel;
    private final boolean closable;

    Category(Level defaultLevel, boolean closable) {
        this.defaultLevel = defaultLevel;
        this.closable = closable;
    }

    public Level defaultLevel() {
        return defaultLevel;
    }

    public boolean closable() {
        return closable;
    }

    /** 外部使用的编码：小写，如 approval_todo。 */
    public String code() {
        return name().toLowerCase(Locale.ROOT);
    }

    public static Optional<Category> fromCode(String code) {
        return Arrays.stream(values()).filter(c -> c.code().equals(code)).findFirst();
    }
}
