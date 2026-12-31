package com.basira.data.domain;

import com.basira.sdk.core.error.ErrorCode;

/** 数据/知识服务的错误码。英文、阿拉伯文在 META-INF/basira/messages_*.properties。 */
public final class DataErrors {

    private DataErrors() {
    }

    public static final ErrorCode ASSET_NOT_FOUND = ErrorCode.of("DATA-NOTFOUND-0001", "素材不存在");
    public static final ErrorCode OBJECT_NOT_FOUND = ErrorCode.of("DATA-NOTFOUND-0002", "图谱对象不存在");
    public static final ErrorCode ASSESSMENT_NOT_FOUND = ErrorCode.of("DATA-NOTFOUND-0003", "研判结论不存在");
    public static final ErrorCode KB_NOT_FOUND = ErrorCode.of("DATA-NOTFOUND-0004", "知识库文档不存在");
    public static final ErrorCode BAD_REQUEST = ErrorCode.of("DATA-VALID-0001", "请求内容不合法");
    public static final ErrorCode ONTOLOGY_VIOLATION = ErrorCode.of("DATA-VALID-0002", "不符合本体定义");
    public static final ErrorCode ASSET_STATE = ErrorCode.of("DATA-STATE-0001", "素材当前状态不允许此操作");
    public static final ErrorCode OBJECT_STATE = ErrorCode.of("DATA-STATE-0002", "对象当前状态不允许此操作");
    public static final ErrorCode VERSION_CONFLICT = ErrorCode.of("DATA-CONFLICT-0001", "对象已被修改，请刷新后重试");
    public static final ErrorCode IDENTIFIER_TAKEN = ErrorCode.of("DATA-CONFLICT-0002", "识别码已被本组织的另一个实体使用");
    public static final ErrorCode ORG_NOT_ALLOWED = ErrorCode.of("DATA-ORG-0001", "当前组织不能执行此操作");
    public static final ErrorCode ORG_ARCHIVED = ErrorCode.of("DATA-ORG-0002", "组织已归档，数据只读");
    public static final ErrorCode QUERY_LIMIT = ErrorCode.of("DATA-LIMIT-0001", "查询超时或范围过大，请缩小范围");
    public static final ErrorCode STORE_UNAVAILABLE = ErrorCode.of("DATA-UNAVAIL-0001", "文件存储暂时不可用，请稍后重试");
    public static final ErrorCode ONTOLOGY_UNAVAILABLE = ErrorCode.of("DATA-UNAVAIL-0002", "本体暂时不可用，请稍后重试");
    public static final ErrorCode SEMANTIC_UNAVAILABLE = ErrorCode.of("DATA-UNAVAIL-0003", "语义检索暂时不可用，请改用关键词检索");
}
