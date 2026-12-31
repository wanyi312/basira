package com.basira.biz.support;

import com.basira.biz.domain.BizErrors;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 读取请求体字段的辅助方法：类型不符或超长时抛出 BIZ-VALID-0001（带字段名）。 */
public final class Json {

    private Json() {
    }

    public static BasiraException bad(String field) {
        return new BasiraException(BizErrors.BAD_REQUEST, Msg.of("biz.field", field));
    }

    public static String text(Map<String, Object> m, String k, int max, boolean required) {
        Object v = m == null ? null : m.get(k);
        if (v == null || (v instanceof String s && s.isBlank())) {
            if (required) {
                throw bad(k);
            }
            return null;
        }
        if (!(v instanceof String s) || s.length() > max) {
            throw bad(k);
        }
        return s.strip();
    }

    public static Integer integer(Map<String, Object> m, String k, int min, int max, boolean required) {
        Object v = m == null ? null : m.get(k);
        if (v == null) {
            if (required) {
                throw bad(k);
            }
            return null;
        }
        if (!(v instanceof Number n) || n.doubleValue() != Math.rint(n.doubleValue()) || n.intValue() < min || n.intValue() > max) {
            throw bad(k);
        }
        return n.intValue();
    }

    public static Double number(Object v, String field) {
        if (v == null) {
            return null;
        }
        if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue())) {
            throw bad(field);
        }
        return n.doubleValue();
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Map<String, Object> m, String k, boolean required) {
        Object v = m == null ? null : m.get(k);
        if (v == null) {
            if (required) {
                throw bad(k);
            }
            return null;
        }
        if (!(v instanceof Map<?, ?>)) {
            throw bad(k);
        }
        return (Map<String, Object>) v;
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> maps(Object v, String field) {
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> l)) {
            throw bad(field);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof Map<?, ?>)) {
                throw bad(field);
            }
            out.add((Map<String, Object>) o);
        }
        return out;
    }

    public static List<String> strings(Object v, String field, int maxItems, int maxLen) {
        if (v == null) {
            return List.of();
        }
        if (!(v instanceof List<?> l) || l.size() > maxItems) {
            throw bad(field);
        }
        List<String> out = new ArrayList<>();
        for (Object o : l) {
            if (!(o instanceof String s) || s.isBlank() || s.length() > maxLen) {
                throw bad(field);
            }
            out.add(s.strip());
        }
        return out;
    }

    public static int expectedVersion(Map<String, Object> body) {
        return integer(body, "expected_version", 1, Integer.MAX_VALUE, true);
    }
}
