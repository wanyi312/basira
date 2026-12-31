package com.basira.sdk.data;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记按组织隔离的实体，对应的表必须有 {@code org_id} 列。
 * <ul>
 *   <li>查询：追加 {@code org_id = 当前组织}；{@code publicReadable = true} 时为 {@code org_id IN (当前组织, 'PUBLIC')}</li>
 *   <li>新增：强制写入当前组织；传入其他组织时拒绝</li>
 *   <li>修改、删除：追加 {@code org_id = 当前组织}</li>
 * </ul>
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface OrgScoped {

    /** 所有组织是否都能读到本表中 {@code org_id = 'PUBLIC'} 的数据。 */
    boolean publicReadable() default false;
}
