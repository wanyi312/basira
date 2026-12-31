package com.basira.sdk.audit;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 方法执行后发出审计事件（成功或失败都发）。
 * {@code objectId} 为 SpEL 表达式，可引用方法参数（{@code #reportId}）和返回值（{@code #result}）。
 * 敏感操作（{@code sensitive = true}，或权限点在 permissions.yml 中声明为敏感）走 outbox。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Audited {

    String action();

    String objectType() default "";

    String objectId() default "";

    boolean sensitive() default false;
}
