package com.basira.sdk.security;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 要求当前用户拥有指定权限点。用到的权限点必须在本服务的 {@code permissions.yml} 中声明，否则服务启动失败。
 * 在代管会话中，还要求权限点的“资源”一段在代管授权范围内。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface RequirePermission {

    /** 权限点，形如 {@code biz.report:submit}；写多个时拥有其中任意一个即可。 */
    String[] value();
}
