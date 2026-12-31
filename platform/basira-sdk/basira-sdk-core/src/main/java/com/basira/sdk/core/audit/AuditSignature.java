package com.basira.sdk.core.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 审计事件的发送方签名（评审 Z18 / R3-P14）。
 * <p>
 * 每个服务一个签名密钥（Secret {@code basira-audit-signing} 中以服务名为键），审计服务持有全部密钥。事件的
 * {@code sig} 字段为 {@code v1:<hex>}，即对“去掉 sig 之后的事件”的规范化 JSON 计算 HMAC-SHA256。审计服务按事件中的
 * {@code service} 取密钥校验，因此拿到某个服务的 Kafka 账号也不能冒用其他服务写审计记录。
 * <p>
 * 规范化：先按 JSON 解析成 Map/List/标量（与审计服务读到的类型一致；事件经 outbox 的 JSONB 往返后字段顺序会变），
 * 再按键排序、无空白输出。
 */
public final class AuditSignature {

    public static final String FIELD = "sig";
    private static final String VERSION = "v1:";
    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(SerializationFeature.INDENT_OUTPUT, false);
    private static final TypeReference<LinkedHashMap<String, Object>> MAP = new TypeReference<>() { };

    private AuditSignature() {
    }

    /** 给 JSON 事件加签名，返回新的 JSON。key 为空时原样返回（未配置签名密钥）。 */
    public static String sign(String eventJson, String key) {
        if (key == null || key.isBlank()) {
            return eventJson;
        }
        try {
            Map<String, Object> m = JSON.readValue(eventJson, MAP);
            m.remove(FIELD);
            String sig = VERSION + hmac(key, canonical(m));
            m.put(FIELD, sig);
            return JSON.writeValueAsString(m);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** 校验结果。 */
    public enum Check { VALID, MISSING, INVALID }

    /** 校验原始 JSON（用与签名时相同的解析方式，避免数字类型差异）。 */
    public static Check verify(String eventJson, String key) {
        try {
            return verify(JSON.readValue(eventJson, MAP), key);
        } catch (JsonProcessingException e) {
            return Check.INVALID;
        }
    }

    /** 校验已解析的事件（不修改参数）。 */
    public static Check verify(Map<String, Object> event, String key) {
        Object sig = event.get(FIELD);
        if (!(sig instanceof String s) || !s.startsWith(VERSION)) {
            return sig == null ? Check.MISSING : Check.INVALID;
        }
        Map<String, Object> copy = new LinkedHashMap<>(event);
        copy.remove(FIELD);
        byte[] expected = (VERSION + hmac(key, canonical(copy))).getBytes(StandardCharsets.US_ASCII);
        return MessageDigest.isEqual(expected, s.getBytes(StandardCharsets.US_ASCII)) ? Check.VALID : Check.INVALID;
    }

    static String canonical(Object value) {
        try {
            return JSON.writeValueAsString(normalize(value));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static Object normalize(Object v) {
        if (v instanceof Map<?, ?> m) {
            TreeMap<String, Object> t = new TreeMap<>();
            m.forEach((k, x) -> t.put(String.valueOf(k), normalize(x)));
            return t;
        }
        if (v instanceof List<?> l) {
            List<Object> out = new ArrayList<>(l.size());
            l.forEach(x -> out.add(normalize(x)));
            return out;
        }
        return v;
    }

    private static String hmac(String key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.strip().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(data.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
