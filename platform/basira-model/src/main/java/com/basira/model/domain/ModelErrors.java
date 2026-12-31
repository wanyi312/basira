package com.basira.model.domain;

import com.basira.sdk.core.error.ErrorCode;

/** 模型引擎服务的错误码。英文、阿拉伯文在 META-INF/basira/messages_*.properties。 */
public final class ModelErrors {

    private ModelErrors() {
    }

    public static final ErrorCode JOB_NOT_FOUND = ErrorCode.of("ME-NOTFOUND-0001", "作业不存在");
    public static final ErrorCode CONFIG_NOT_FOUND = ErrorCode.of("ME-NOTFOUND-0002", "配置不存在");
    public static final ErrorCode ASSET_NOT_FOUND = ErrorCode.of("ME-NOTFOUND-0003", "素材不存在");
    public static final ErrorCode BAD_REQUEST = ErrorCode.of("ME-VALID-0001", "请求内容不合法");
    public static final ErrorCode STATE = ErrorCode.of("ME-STATE-0001", "当前状态不允许此操作");
    public static final ErrorCode VERSION_CONFLICT = ErrorCode.of("ME-CONFLICT-0001", "配置已被修改，请刷新后重试");
    public static final ErrorCode ORG_NOT_ALLOWED = ErrorCode.of("ME-ORG-0001", "当前组织不能执行此操作");
    public static final ErrorCode QUOTA = ErrorCode.of("ME-LIMIT-0001", "本组织今日的模型处理量已用完");
    public static final ErrorCode CONTENT_REJECTED = ErrorCode.of("ME-STATE-0002", "这段内容被模型服务的内容审核拒绝，暂时无法处理");
    public static final ErrorCode BUSY = ErrorCode.of("ME-LIMIT-0002", "模型繁忙，请稍后重试");
    public static final ErrorCode NO_PROVIDER = ErrorCode.of("ME-UNAVAIL-0001", "暂时没有可用的模型，请稍后重试");
    public static final ErrorCode DEPENDENCY = ErrorCode.of("ME-UNAVAIL-0002", "依赖的服务暂时不可用，请稍后重试");
}
