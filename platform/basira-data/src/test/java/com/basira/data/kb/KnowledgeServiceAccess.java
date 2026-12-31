package com.basira.data.kb;

import java.util.List;

/** 测试访问包内的切分函数：返回 [标题, 正文]。 */
public final class KnowledgeServiceAccess {
    private KnowledgeServiceAccess() {
    }

    public static List<String[]> chunk(String text) {
        return KnowledgeService.chunk(text).stream().map(c -> new String[]{c.heading(), c.text()}).toList();
    }
}
