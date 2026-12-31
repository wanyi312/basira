package com.basira.sdk.data;

import com.basira.sdk.context.BasiraContext;

/** 跨组织访问发生时的回调，审计模块用它记录（审计服务据此触发 SEC-CROSS-ORG 告警）。 */
public interface CrossOrgAccessListener {

    void onCrossOrgAccess(BasiraContext ctx, String method, String reason);
}
