package com.basira.ntf.recipient;

import java.util.List;
import java.util.Set;

/**
 * 一个组织内的收件人：规则解析出的账号必须都属于 {@code orgId}，不属于的被丢弃。
 * 一条消息写在收件人所在组织下，每个组织一条。
 */
public record Audience(String orgId, List<RecipientRule> rules, Set<String> exclude) {

    public Audience {
        rules = List.copyOf(rules);
        exclude = exclude == null ? Set.of() : Set.copyOf(exclude);
    }

    public static Audience of(String orgId, List<RecipientRule> rules) {
        return new Audience(orgId, rules, Set.of());
    }
}
