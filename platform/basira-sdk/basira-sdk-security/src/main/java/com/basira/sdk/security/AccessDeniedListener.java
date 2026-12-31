package com.basira.sdk.security;

import com.basira.sdk.context.BasiraContext;

/** 权限拒绝时的回调，审计模块用它发出 outcome=DENIED 的审计事件。 */
public interface AccessDeniedListener {

    void onDenied(BasiraContext ctx, String permission, String reason);
}
