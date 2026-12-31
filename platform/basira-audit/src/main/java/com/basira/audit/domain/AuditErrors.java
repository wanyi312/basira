package com.basira.audit.domain;

import com.basira.sdk.core.error.ErrorCode;

/** 审计服务的错误码。英文、阿拉伯文在 META-INF/basira/messages_*.properties。 */
public final class AuditErrors {

    private AuditErrors() {
    }

    public static final ErrorCode RECORD_NOT_FOUND = ErrorCode.of("AUDIT-NOTFOUND-0001", "审计记录不存在或无权查看");
    public static final ErrorCode EXPORT_NOT_FOUND = ErrorCode.of("AUDIT-NOTFOUND-0002", "导出任务不存在");
    public static final ErrorCode ALERT_NOT_FOUND = ErrorCode.of("AUDIT-NOTFOUND-0003", "安全告警不存在");
    public static final ErrorCode BAD_REQUEST = ErrorCode.of("AUDIT-VALID-0001", "请求内容不合法");
    public static final ErrorCode STATE = ErrorCode.of("AUDIT-STATE-0001", "当前状态不允许此操作");
    public static final ErrorCode VERSION_CONFLICT = ErrorCode.of("AUDIT-CONFLICT-0001", "数据已被修改，请刷新后重试");
    public static final ErrorCode QUERY_LIMIT = ErrorCode.of("AUDIT-LIMIT-0001", "查询超时，请缩小时间范围");
    public static final ErrorCode ARCHIVE_NOT_FOUND = ErrorCode.of("AUDIT-NOTFOUND-0004", "该月没有已归档的审计记录");
    public static final ErrorCode ARCHIVE_TAMPERED = ErrorCode.of("AUDIT-STATE-0002", "归档文件校验未通过，可能已被篡改");
    public static final ErrorCode STORE_UNAVAILABLE = ErrorCode.of("AUDIT-UNAVAIL-0001", "对象存储暂时不可用，请稍后重试");
}
