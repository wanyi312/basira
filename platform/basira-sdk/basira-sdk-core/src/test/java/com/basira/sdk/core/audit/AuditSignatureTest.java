package com.basira.sdk.core.audit;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AuditSignatureTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void signedEventsVerifyAfterReorderingAndTamperingIsDetected() throws Exception {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("service", "basira-biz");
        e.put("producer_seq", 42);
        e.put("changes", Map.of("score", 0.00001, "ids", List.of("A", "B"), "name", "عين"));
        e.put("trace_id", null);
        String signed = AuditSignature.sign(JSON.writeValueAsString(e), "k-biz");
        assertThat(signed).contains("\"sig\":\"v1:");
        assertThat(AuditSignature.verify(signed, "k-biz")).isEqualTo(AuditSignature.Check.VALID);

        // outbox 的 JSONB 往返后字段顺序、数字写法会变：仍然有效
        @SuppressWarnings("unchecked")
        Map<String, Object> parsed = JSON.readValue(signed, Map.class);
        Map<String, Object> reordered = new LinkedHashMap<>();
        List.of("trace_id", "sig", "changes", "producer_seq", "service").forEach(k -> reordered.put(k, parsed.get(k)));
        String jsonb = JSON.writeValueAsString(reordered).replace("1.0E-5", "0.000010");
        assertThat(AuditSignature.verify(jsonb, "k-biz")).isEqualTo(AuditSignature.Check.VALID);

        // 改了内容、换了服务名、用别的服务的密钥：无效
        assertThat(AuditSignature.verify(signed.replace("basira-biz", "basira-iam"), "k-biz")).isEqualTo(AuditSignature.Check.INVALID);
        assertThat(AuditSignature.verify(signed.replace("42", "43"), "k-biz")).isEqualTo(AuditSignature.Check.INVALID);
        assertThat(AuditSignature.verify(signed, "k-iam")).isEqualTo(AuditSignature.Check.INVALID);
        // 没有签名
        assertThat(AuditSignature.verify(JSON.writeValueAsString(e), "k-biz")).isEqualTo(AuditSignature.Check.MISSING);
        // 没有密钥时不签名
        assertThat(AuditSignature.sign("{\"a\":1}", "")).isEqualTo("{\"a\":1}");
    }
}
