package com.basira.sdk.core.crypto;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.SdkErrors;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.crypto.RSASSAVerifier;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;

/**
 * 校验 RS256 令牌：签名、签发者、有效期（允许 30 秒时钟偏差）。不做会话吊销和授权版本检查，那些由安全模块完成。
 * 只接受 RS256，拒绝 {@code alg=none} 和 HMAC 类算法，防止算法混淆攻击。
 */
public final class TokenVerifier {

    private static final Duration SKEW = Duration.ofSeconds(30);

    private final JwksSource jwks;
    private final String issuer;
    private final Clock clock;

    public TokenVerifier(JwksSource jwks, String issuer, Clock clock) {
        this.jwks = jwks;
        this.issuer = issuer;
        this.clock = clock;
    }

    public Map<String, Object> verify(String token) {
        SignedJWT jwt;
        try {
            jwt = SignedJWT.parse(token);
        } catch (Exception e) {
            throw invalid("unparseable");
        }
        if (!JWSAlgorithm.RS256.equals(jwt.getHeader().getAlgorithm())) {
            throw invalid("algorithm");
        }
        String kid = jwt.getHeader().getKeyID();
        JWK key = kid == null ? null : jwks.current().getKeyByKeyId(kid);
        if (key == null && kid != null) {
            key = jwks.refresh().getKeyByKeyId(kid);
        }
        if (!(key instanceof RSAKey rsa)) {
            throw invalid("unknown key");
        }
        JWTClaimsSet claims;
        try {
            if (!jwt.verify(new RSASSAVerifier(rsa))) {
                throw invalid("signature");
            }
            claims = jwt.getJWTClaimsSet();
        } catch (BasiraException e) {
            throw e;
        } catch (Exception e) {
            throw invalid("signature");
        }
        if (!issuer.equals(claims.getIssuer())) {
            throw invalid("issuer");
        }
        Instant now = clock.instant();
        Date exp = claims.getExpirationTime();
        if (exp == null) {
            throw invalid("no expiry");
        }
        if (now.isAfter(exp.toInstant().plus(SKEW))) {
            throw new BasiraException(SdkErrors.TOKEN_EXPIRED);
        }
        Date nbf = claims.getNotBeforeTime();
        if (nbf != null && now.isBefore(nbf.toInstant().minus(SKEW))) {
            throw invalid("not yet valid");
        }
        return claims.getClaims();
    }

    private static BasiraException invalid(String reason) {
        return new BasiraException(SdkErrors.TOKEN_INVALID, Map.of("reason", reason));
    }
}
