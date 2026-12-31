package com.basira.ntf.recipient;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * 事件中描述“发给谁”的规则（《通知交付服务详细设计》第 2 章）。
 *
 * @param kind ACCOUNT、ROLE、ORG
 */
public record RecipientRule(String kind, String accountId, String orgId, String roleCode) {

    public static RecipientRule account(String accountId) {
        return new RecipientRule("ACCOUNT", accountId, null, null);
    }

    public static RecipientRule role(String orgId, String roleCode) {
        return new RecipientRule("ROLE", null, orgId, roleCode);
    }

    public static RecipientRule org(String orgId) {
        return new RecipientRule("ORG", null, orgId, null);
    }

    public static List<RecipientRule> accounts(Collection<String> ids) {
        return ids.stream().filter(java.util.Objects::nonNull).map(RecipientRule::account).toList();
    }

    /** 解析事件数据中的 {@code recipients} 数组；无法识别的条目忽略。 */
    @SuppressWarnings("unchecked")
    public static List<RecipientRule> parse(Object value) {
        List<RecipientRule> out = new ArrayList<>();
        if (value instanceof Collection<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    Map<String, Object> r = (Map<String, Object>) m;
                    String kind = String.valueOf(r.get("kind"));
                    switch (kind) {
                        case "ACCOUNT" -> {
                            if (r.get("account_id") != null) {
                                out.add(account(r.get("account_id").toString()));
                            }
                        }
                        case "ROLE" -> {
                            if (r.get("org_id") != null && r.get("role_code") != null) {
                                out.add(role(r.get("org_id").toString(), r.get("role_code").toString()));
                            }
                        }
                        case "ORG" -> {
                            if (r.get("org_id") != null) {
                                out.add(org(r.get("org_id").toString()));
                            }
                        }
                        default -> {
                        }
                    }
                }
            }
        }
        return out;
    }
}
