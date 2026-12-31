package com.basira.biz.domain;

import com.basira.sdk.core.error.ErrorCode;

/** 业务服务的错误码。英文、阿拉伯文在 META-INF/basira/messages_*.properties。 */
public final class BizErrors {

    private BizErrors() {
    }

    public static final ErrorCode NOT_FOUND = ErrorCode.of("BIZ-NOTFOUND-0001", "对象不存在或无权访问");
    public static final ErrorCode BAD_REQUEST = ErrorCode.of("BIZ-VALID-0001", "请求内容不合法");
    public static final ErrorCode STATE = ErrorCode.of("BIZ-STATE-0001", "当前状态不允许此操作");
    public static final ErrorCode LOCKED = ErrorCode.of("BIZ-STATE-0002", "对象正在审批中，不能修改");
    public static final ErrorCode VERSION_CONFLICT = ErrorCode.of("BIZ-CONFLICT-0001", "数据已被修改，请刷新后重试");
    public static final ErrorCode APPROVAL_PENDING = ErrorCode.of("BIZ-CONFLICT-0002", "该对象已有进行中的审批");
    public static final ErrorCode NOT_OWNER = ErrorCode.of("BIZ-PERM-0002", "只有创建人可以修改");
    public static final ErrorCode NOT_CANDIDATE = ErrorCode.of("BIZ-PERM-0001", "您不是该审批任务的处理人");
    public static final ErrorCode QUERY_LIMIT = ErrorCode.of("BIZ-LIMIT-0001", "查询超时，请缩小范围");
    public static final ErrorCode DEPENDENCY = ErrorCode.of("BIZ-UNAVAIL-0001", "依赖的服务暂时不可用，请稍后重试");
}
