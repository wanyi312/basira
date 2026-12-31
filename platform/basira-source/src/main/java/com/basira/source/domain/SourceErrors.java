package com.basira.source.domain;

import com.basira.sdk.core.error.ErrorCode;

/** 信源服务的错误码。英文、阿拉伯文在 META-INF/basira/messages_*.properties。 */
public final class SourceErrors {

    private SourceErrors() {
    }

    public static final ErrorCode SOURCE_NOT_FOUND = ErrorCode.of("SRC-NOTFOUND-0001", "信源不存在");
    public static final ErrorCode UPLOAD_NOT_FOUND = ErrorCode.of("SRC-NOTFOUND-0002", "上传记录不存在");
    public static final ErrorCode AREA_NOT_FOUND = ErrorCode.of("SRC-NOTFOUND-0003", "采集区域不存在");
    public static final ErrorCode BAD_SOURCE = ErrorCode.of("SRC-VALID-0001", "信源配置不合法");
    public static final ErrorCode BAD_UPLOAD = ErrorCode.of("SRC-VALID-0002", "上传请求不合法");
    public static final ErrorCode BAD_AREA = ErrorCode.of("SRC-VALID-0003", "采集区域不合法");
    public static final ErrorCode UPLOAD_STATE = ErrorCode.of("SRC-STATE-0001", "上传已结束或已过期");
    public static final ErrorCode UPLOAD_QUOTA = ErrorCode.of("SRC-LIMIT-0001", "本组织今日上传量已达上限");
    public static final ErrorCode BAD_SEARCH = ErrorCode.of("SRC-VALID-0004", "搜索请求不合法");
    public static final ErrorCode SEARCH_NOT_FOUND = ErrorCode.of("SRC-NOTFOUND-0004", "搜索记录不存在");
    public static final ErrorCode SEARCH_QUOTA = ErrorCode.of("SRC-LIMIT-0002", "搜索次数已达上限");
    public static final ErrorCode SEARCH_FAILED = ErrorCode.of("SRC-UNAVAIL-0002", "外部搜索暂时不可用");
    public static final ErrorCode SITUATION_DISABLED = ErrorCode.of("SRC-NOTFOUND-0005", "未配置态势地图数据");
    public static final ErrorCode SITUATION_UNAVAILABLE = ErrorCode.of("SRC-UNAVAIL-0003", "态势地图数据暂时不可用");
    public static final ErrorCode BAD_TILE = ErrorCode.of("SRC-VALID-0005", "地图请求不合法");
    public static final ErrorCode DATA_UNAVAILABLE = ErrorCode.of("SRC-UNAVAIL-0001", "数据服务暂时不可用，请稍后重试");
}
