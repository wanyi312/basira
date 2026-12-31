package com.basira.audit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.audit.chain.AnchorSigner;
import com.basira.audit.chain.AuditRecord;
import com.basira.audit.chain.Canonical;
import com.basira.audit.chain.HashChain;
import com.basira.audit.query.Criteria;
import com.basira.audit.query.Scope;
import com.basira.sdk.core.error.BasiraException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AuditUnitTest {

    @Test
    void canonicalJsonIsOrderIndependent() {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("z", 1);
        a.put("a", Map.of("y", List.of(Map.of("b", 2, "a", 1)), "x", "中文"));
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("a", Map.of("x", "中文", "y", List.of(Map.of("a", 1, "b", 2))));
        b.put("z", 1);
        assertThat(Canonical.json(a)).isEqualTo(Canonical.json(b))
                .isEqualTo("{\"a\":{\"x\":\"中文\",\"y\":[{\"a\":1,\"b\":2}]},\"z\":1}");
    }

    @Test
    void hashCoversEveryFieldAndPosition() {
        AuditRecord r = record("SUCCESS", "reason");
        String h = HashChain.hash(1, 5, AuditRecord.GENESIS, r);
        assertThat(h).hasSize(64).isEqualTo(HashChain.hash(1, 5, AuditRecord.GENESIS, record("SUCCESS", "reason")));
        assertThat(HashChain.hash(1, 6, AuditRecord.GENESIS, r)).isNotEqualTo(h);
        assertThat(HashChain.hash(2, 5, AuditRecord.GENESIS, r)).isNotEqualTo(h);
        assertThat(HashChain.hash(1, 5, "1".repeat(64), r)).isNotEqualTo(h);
        assertThat(HashChain.hash(1, 5, AuditRecord.GENESIS, record("FAILURE", "reason"))).isNotEqualTo(h);
        assertThat(HashChain.hash(1, 5, AuditRecord.GENESIS, record("SUCCESS", null))).isNotEqualTo(h);
        // 截断到微秒：数据库读回的时间与写入时一致
        assertThat(AuditRecord.micros(Instant.parse("2026-01-01T00:00:00.123456789Z")).toString())
                .isEqualTo("2026-01-01T00:00:00.123456Z");
    }

    @Test
    void signerVerifiesOldKeysAfterRotation() throws Exception {
        KeyPair k1 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        KeyPair k2 = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        AnchorSigner old = new AnchorSigner("k1", k1.getPrivate(), k1.getPublic(), Map.of());
        String sig = old.sign("payload");
        AnchorSigner rotated = new AnchorSigner("k2", k2.getPrivate(), k2.getPublic(), Map.of("k1", k1.getPublic()));
        assertThat(rotated.verify("k1", "payload", sig)).isTrue();
        assertThat(rotated.verify("k1", "payload2", sig)).isFalse();
        assertThat(rotated.verify("k2", "payload", sig)).isFalse();
        assertThat(rotated.verify("k3", "payload", sig)).isFalse();
        assertThat(rotated.verify("k1", "payload", "not-base64!")).isFalse();
        assertThat(new AnchorSigner("k", null, null, Map.of()).canSign()).isFalse();
    }

    @Test
    void criteriaRequireBoundedRange() {
        Map<String, Object> ok = new LinkedHashMap<>(Map.of("from", "2026-01-01T00:00:00Z", "to", "2026-01-31T00:00:00Z",
                "action", "iam.%_*", "unknown", "x"));
        Criteria c = Criteria.parse(ok, Duration.ofDays(31));
        List<Object> args = new ArrayList<>();
        String sql = c.sql(args);
        assertThat(sql).contains("action LIKE ?").doesNotContain("unknown");
        assertThat(args.get(2)).isEqualTo("iam.\\%\\_%");
        assertThatThrownBy(() -> Criteria.parse(Map.of("from", "2026-01-01T00:00:00Z", "to", "2026-03-01T00:00:00Z"),
                Duration.ofDays(31))).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> Criteria.parse(Map.of("from", "2026-01-02T00:00:00Z", "to", "2026-01-01T00:00:00Z"),
                Duration.ofDays(31))).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> Criteria.parse(Map.of("to", "2026-01-01T00:00:00Z"), Duration.ofDays(31)))
                .isInstanceOf(BasiraException.class);
        Criteria.Cursor cur = new Criteria.Cursor(Instant.parse("2026-01-01T00:00:00.5Z"), 3, 42);
        assertThat(Criteria.Cursor.decode(cur.encode())).isEqualTo(cur);
        assertThatThrownBy(() -> Criteria.Cursor.decode("@@")).isInstanceOf(BasiraException.class);
    }

    @Test
    void scopeConditions() {
        List<Object> args = new ArrayList<>();
        assertThat(new Scope("P-AUD", true, false, null).sql(args)).isEqualTo("(actor_id <> ?)");
        assertThat(args).containsExactly("P-AUD");
        args.clear();
        assertThat(new Scope("P-SEC", false, true, null).sql(args)).isEqualTo("(actor_admin_type = 'SEC_AUDITOR')");
        assertThat(args).isEmpty();
        assertThat(new Scope("U", false, false, "ORG-A").sql(args)).isEqualTo("((org_id = ? OR actor_org_id = ?))");
        assertThat(new Scope("U", false, false, null).sql(new ArrayList<>())).isEqualTo("(false)");
        Scope s = new Scope("P", true, true, "ORG-A");
        assertThat(Scope.fromMap(s.toMap())).isEqualTo(s);
    }

    private static AuditRecord record(String outcome, String reason) {
        Instant t = Instant.parse("2026-01-01T00:00:00.123456Z");
        return new AuditRecord(0, 0, "AU-1", t, t, "svc", "svc/1", 1, "TR", "USER", "U-1", "ORG-A", List.of("ORG-A:MEMBER"),
                null, "10.0.0.1", null, null, "ORG-A", "x.y:z", "thing", "T-1", outcome, "NORMAL", reason, "{\"a\":[1,2]}",
                null, null);
    }

    @org.junit.jupiter.api.Test
    void producerSignaturesAreCheckedByMode(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        java.nio.file.Files.writeString(dir.resolve("basira-biz"), "k-biz\n");
        java.nio.file.Files.writeString(dir.resolve("basira-iam"), "k-iam");
        String ev = "{\"service\":\"basira-biz\",\"producer_seq\":1}";
        byte[] good = com.basira.sdk.core.audit.AuditSignature.sign(ev, "k-biz").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] forged = com.basira.sdk.core.audit.AuditSignature.sign(ev, "k-iam").getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] unsigned = ev.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var enforce = com.basira.audit.ingest.ProducerSignatures.fromDirectory("enforce", dir.toString());
        org.assertj.core.api.Assertions.assertThat(enforce.check("basira-biz", good)).isNull();
        // 用 iam 的密钥冒充 biz、没有签名、未登记的服务：拒收
        org.assertj.core.api.Assertions.assertThat(enforce.check("basira-biz", forged)).contains("invalid");
        org.assertj.core.api.Assertions.assertThat(enforce.check("basira-biz", unsigned)).contains("missing");
        org.assertj.core.api.Assertions.assertThat(enforce.check("basira-evil", good)).contains("unknown service");
        // warn：照常接受
        var warn = com.basira.audit.ingest.ProducerSignatures.fromDirectory("warn", dir.toString());
        org.assertj.core.api.Assertions.assertThat(warn.check("basira-biz", forged)).isNull();
        // enforce 但没有密钥：启动失败，避免全部审计事件被拒
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> com.basira.audit.ingest.ProducerSignatures.fromDirectory("enforce",
                dir.resolve("none").toString())).isInstanceOf(IllegalStateException.class);
    }
}
