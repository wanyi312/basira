package com.basira.sdk.data;

import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import java.util.List;

/**
 * 给没有拦截器的存储（Neo4j、Elasticsearch、向量库）使用：取当前生效的组织范围，由查询层显式加入条件。
 */
public final class OrgFilter {

    private OrgFilter() {
    }

    /** 可读的组织：本组织，以及（如果数据公开可读）PUBLIC。没有上下文时抛异常。 */
    public static List<String> readableOrgs(boolean includePublic) {
        String org = ContextHolder.require().orgId();
        return includePublic && !Orgs.PUBLIC.equals(org) ? List.of(org, Orgs.PUBLIC) : List.of(org);
    }
}
