package com.basira.sdk.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.sdk.core.crypto.AesGcmFieldCipher;
import com.basira.sdk.core.crypto.BcryptPasswordHasher;
import com.basira.sdk.core.crypto.JwksSource;
import com.basira.sdk.core.crypto.TokenSigner;
import com.basira.sdk.core.crypto.TokenVerifier;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.ErrorCategory;
import com.basira.sdk.core.error.ErrorCode;
import com.basira.sdk.core.error.SdkErrors;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.core.text.MatchKeys;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class CoreTest {

    @Test
    void errorCodeParsesCategoryAndRejectsMalformedCodes() {
        assertThat(ErrorCode.of("IAM-AUTH-0006", "x").httpStatus()).isEqualTo(401);
        assertThat(SdkErrors.CROSS_ORG_WRITE.category()).isEqualTo(ErrorCategory.ORG);
        assertThatThrownBy(() -> ErrorCode.of("IAM-AUTH-6", "x")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ErrorCode.of("IAM-OOPS-0001", "x")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void idsArePrefixedUniqueAndFitVarchar32() {
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < 10_000; i++) {
            String id = Ids.next("ACC");
            assertThat(id).matches("ACC-[0-9A-HJKMNP-TV-Z]{26}").hasSizeLessThanOrEqualTo(32);
            assertThat(seen.add(id)).isTrue();
        }
        assertThatThrownBy(() -> Ids.next("acc")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void matchKeysNormalizeWidthCasePunctuationAndArabicMarks() {
        assertThat(MatchKeys.nameKey("Talon  Wing-Unit")).isEqualTo(MatchKeys.nameKey("ＴＡＬＯＮ wing unit"));
        // 带元音符号与延长符的阿拉伯文应与不带的写法一致
        assertThat(MatchKeys.nameKey("أَفْعَى")).isEqualTo(MatchKeys.nameKey("أفعى"));
        assertThat(MatchKeys.nameKey("مـحـمد")).isEqualTo(MatchKeys.nameKey("محمد"));
        assertThat(MatchKeys.nameKey(" -- ")).isNull();
        assertThat(MatchKeys.identifierKey("callsign", "ira 6521")).isEqualTo("id:callsign:IRA6521");
        assertThat(MatchKeys.keys("Falcon", List.of("FALCON-1"), Map.of("mmsi", "412-345-678")))
                .containsExactly("n:falcon", "n:falcon1", "id:mmsi:412345678");
    }

    @Test
    void aesGcmRoundTripsDetectsTamperingAndSupportsKeyRotation() {
        byte[] k1 = new byte[32];
        byte[] k2 = new byte[32];
        k2[0] = 1;
        var oldCipher = new AesGcmFieldCipher(Map.of(1, k1), 1);
        byte[] ct = oldCipher.encrypt("13800138000".getBytes());
        var rotated = new AesGcmFieldCipher(Map.of(1, k1, 2, k2), 2);
        assertThat(new String(rotated.decrypt(ct))).isEqualTo("13800138000");
        assertThat(rotated.encrypt(new byte[]{1})[0]).isEqualTo((byte) 2);
        ct[ct.length - 1] ^= 1;
        assertThatThrownBy(() -> rotated.decrypt(ct)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void bcryptMatches() {
        var h = new BcryptPasswordHasher(4);
        String hash = h.hash("Secret#2026");
        assertThat(h.matches("Secret#2026", hash)).isTrue();
        assertThat(h.matches("secret#2026", hash)).isFalse();
        assertThat(h.matches("x", null)).isFalse();
    }

    @Test
    void tokenVerifierChecksSignatureIssuerExpiryAlgorithmAndRefreshesUnknownKid() throws Exception {
        RSAKey k1 = new RSAKeyGenerator(2048).keyID("k1").generate();
        RSAKey k2 = new RSAKeyGenerator(2048).keyID("k2").generate();
        AtomicInteger refreshes = new AtomicInteger();
        JwksSource jwks = new JwksSource() {
            public JWKSet current() {
                return new JWKSet(k1.toPublicJWK());
            }

            public JWKSet refresh() {
                refreshes.incrementAndGet();
                return new JWKSet(List.of(k1.toPublicJWK(), k2.toPublicJWK()));
            }
        };
        Instant now = Instant.parse("2026-12-12T08:00:00Z");
        var verifier = new TokenVerifier(jwks, "basira-iam", Clock.fixed(now, ZoneOffset.UTC));
        Map<String, Object> claims = Map.of("iss", "basira-iam", "sub", "ACC-1",
                "exp", Date.from(now.plusSeconds(900)), "org_id", "ORG-1");

        assertThat(verifier.verify(new TokenSigner(k1).sign(claims))).containsEntry("org_id", "ORG-1");
        // 新 kid：先刷新公钥再校验
        assertThat(verifier.verify(new TokenSigner(k2).sign(claims))).containsEntry("sub", "ACC-1");
        assertThat(refreshes.get()).isEqualTo(1);

        assertThatThrownBy(() -> verifier.verify(new TokenSigner(k1).sign(
                Map.of("iss", "evil", "exp", Date.from(now.plusSeconds(60))))))
                .isInstanceOf(BasiraException.class).hasMessageContaining("登录已失效");
        assertThatThrownBy(() -> verifier.verify(new TokenSigner(k1).sign(
                Map.of("iss", "basira-iam", "exp", Date.from(now.minusSeconds(31))))))
                .extracting(e -> ((BasiraException) e).errorCode()).isEqualTo(SdkErrors.TOKEN_EXPIRED);

        // HMAC 签名（算法混淆）一律拒绝
        SignedJWT hs = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.HS256).keyID("k1").build(),
                new JWTClaimsSet.Builder().issuer("basira-iam").expirationTime(Date.from(now.plusSeconds(60))).build());
        hs.sign(new MACSigner(new byte[32]));
        assertThatThrownBy(() -> verifier.verify(hs.serialize())).isInstanceOf(BasiraException.class);

        // 篡改载荷
        String good = new TokenSigner(k1).sign(claims);
        String[] parts = good.split("\\.");
        String forged = parts[0] + "." + java.util.Base64.getUrlEncoder().withoutPadding()
                .encodeToString("{\"iss\":\"basira-iam\",\"org_id\":\"ORG-2\",\"exp\":9999999999}".getBytes()) + "." + parts[2];
        assertThatThrownBy(() -> verifier.verify(forged)).isInstanceOf(BasiraException.class);
    }
}
