package com.basira.iam.domain;

import com.basira.sdk.core.error.ErrorCode;

/** 账号权限服务的错误码。 */
public final class IamErrors {

    private IamErrors() {
    }

    public static final ErrorCode BAD_CREDENTIALS = ErrorCode.of("IAM-AUTH-0010", "工号或密码错误");
    public static final ErrorCode ACCOUNT_LOCKED = ErrorCode.of("IAM-AUTH-0011", "账号已锁定，请稍后再试或联系管理员");
    public static final ErrorCode ACCOUNT_DISABLED = ErrorCode.of("IAM-AUTH-0012", "账号已停用");
    public static final ErrorCode BAD_TICKET = ErrorCode.of("IAM-AUTH-0013", "登录步骤已失效，请重新登录");
    public static final ErrorCode BAD_OTP = ErrorCode.of("IAM-AUTH-0014", "动态口令错误");
    public static final ErrorCode BAD_REFRESH = ErrorCode.of("IAM-AUTH-0015", "登录已失效，请重新登录");
    public static final ErrorCode BAD_CLIENT = ErrorCode.of("IAM-AUTH-0016", "服务凭据无效");

    public static final ErrorCode SOD_VIOLATION = ErrorCode.of("IAM-PERM-0002", "违反职责分离规则");
    public static final ErrorCode OUT_OF_ORG = ErrorCode.of("IAM-PERM-0005", "只能管理本组织的账号和角色");

    public static final ErrorCode WEAK_PASSWORD = ErrorCode.of("IAM-VALID-0003", "密码不符合安全策略");
    public static final ErrorCode DUPLICATE_EMPLOYEE_NO = ErrorCode.of("IAM-VALID-0004", "工号已存在");
    public static final ErrorCode DUPLICATE_ORG_NAME = ErrorCode.of("IAM-VALID-0005", "组织名称已存在");
    public static final ErrorCode BAD_ROLE = ErrorCode.of("IAM-VALID-0006", "角色不存在或不可授予");
    public static final ErrorCode BAD_PERMISSION = ErrorCode.of("IAM-VALID-0007", "权限点不存在或不能放入自定义角色");
    public static final ErrorCode DUPLICATE_ROLE = ErrorCode.of("IAM-VALID-0008", "角色编码已存在");
    public static final ErrorCode BAD_CONFIRMATION = ErrorCode.of("IAM-VALID-0009", "密码或动态口令错误");
    public static final ErrorCode DUPLICATE_CLIENT = ErrorCode.of("IAM-VALID-0010", "服务凭据已存在");

    public static final ErrorCode NOT_FOUND = ErrorCode.of("IAM-NOTFOUND-0001", "对象不存在");
    public static final ErrorCode BAD_STATE = ErrorCode.of("IAM-STATE-0001", "当前状态不允许此操作");
    public static final ErrorCode DELEGATION_INACTIVE = ErrorCode.of("IAM-STATE-0002", "代管授权已失效");
    public static final ErrorCode LAST_HOLDER = ErrorCode.of("IAM-STATE-0003", "必须至少保留一个持有该角色的可用账号");
    public static final ErrorCode ALREADY_BOOTSTRAPPED = ErrorCode.of("IAM-STATE-0004", "平台已初始化，不能重复执行");
}
