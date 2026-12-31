package com.basira.ntf.domain;

import com.basira.sdk.core.error.ErrorCode;

/** 通知交付服务的错误码。英文、阿拉伯文在 META-INF/basira/messages_*.properties。 */
public final class NtfErrors {

    private NtfErrors() {
    }

    public static final ErrorCode MESSAGE_NOT_FOUND = ErrorCode.of("NTF-NOTFOUND-0001", "消息不存在");
    public static final ErrorCode DELIVERY_NOT_FOUND = ErrorCode.of("NTF-NOTFOUND-0002", "交付记录不存在");
    public static final ErrorCode GRANT_NOT_FOUND = ErrorCode.of("NTF-NOTFOUND-0003", "授权不存在");
    public static final ErrorCode GRANT_INACTIVE = ErrorCode.of("NTF-STATE-0001", "授权已过期或已撤销");
    public static final ErrorCode REPORT_REVOKED = ErrorCode.of("NTF-STATE-0002", "报告已撤销");
    public static final ErrorCode NOT_RECIPIENT = ErrorCode.of("NTF-PERM-0001", "您不是该报告的接收人");
    public static final ErrorCode STATS_DENIED = ErrorCode.of("NTF-PERM-0002", "只有报告作者和有权限的人员可以查看回执");
    public static final ErrorCode FOREIGN_RECIPIENT = ErrorCode.of("NTF-VALID-0001", "部分接收人不属于本组织");
    public static final ErrorCode BAD_PREFERENCE = ErrorCode.of("NTF-VALID-0002", "通知设置不合法");
    public static final ErrorCode BIZ_UNAVAILABLE = ErrorCode.of("NTF-UNAVAIL-0001", "报告服务暂时不可用，请稍后重试");
}
