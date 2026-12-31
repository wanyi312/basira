package com.basira.sdk.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 跨组织访问的唯一例外：方法执行期间跳过组织拦截器和行级安全。只供平台级任务使用（例如组织归档），每次调用都记审计。
 * <p>
 * 行级安全的例外在获取数据库连接时设置，因此被标注的方法必须自己开启事务（或不在事务中调用）；
 * 如果在外层事务中调用，连接已经取得，行级安全仍然生效，查询只能看到本组织数据（fail closed）。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface CrossOrgAccess {

    /** 必须说明原因，写入审计。 */
    String reason();
}
