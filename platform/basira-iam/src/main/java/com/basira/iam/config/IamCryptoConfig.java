package com.basira.iam.config;

import com.basira.sdk.core.crypto.AesGcmFieldCipher;
import com.basira.sdk.core.crypto.BcryptPasswordHasher;
import com.basira.sdk.core.crypto.FieldCipher;
import com.basira.sdk.core.crypto.JwksSource;
import com.basira.sdk.core.crypto.PasswordHasher;
import com.basira.sdk.core.crypto.TokenSigner;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.text.ParseException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 签名密钥、本地 JWKS、字段加密、密码哈希。私钥只存在于账号权限服务。 */
@Configuration(proxyBeanMethods = false)
public class IamCryptoConfig {

    private static final Logger log = LoggerFactory.getLogger(IamCryptoConfig.class);

    /**
     * 签名密钥集合。文件可以是单个 JWK，也可以是 JWK Set（{@code {"keys": [...]}}）：轮换时新旧私钥同时存在，
     * 用 {@code iam.signing-kid} 指定签名用的密钥（不指定时用第一个），JWKS 公布全部公钥，
     * 旧密钥签发的令牌在过期前仍能通过校验。旧令牌全部过期后（访问令牌和服务令牌的有效期）再从文件中删除旧密钥。
     */
    @Bean
    JWKSet iamKeySet(IamProperties props) throws IOException, ParseException, JOSEException {
        if (props.signingKeyFile() != null && !props.signingKeyFile().isBlank()) {
            String json = Files.readString(Path.of(props.signingKeyFile()));
            JWKSet set = json.contains("\"keys\"") ? JWKSet.parse(json) : new JWKSet(RSAKey.parse(json));
            if (set.getKeys().isEmpty()) {
                throw new IllegalStateException("iam.signing-key-file contains no keys");
            }
            for (var k : set.getKeys()) {
                if (!(k instanceof RSAKey) || !k.isPrivate() || k.getKeyID() == null) {
                    throw new IllegalStateException("Every signing key must be a private RSA key with a kid");
                }
            }
            return set;
        }
        if (!props.devGenerateKey()) {
            throw new IllegalStateException("iam.signing-key-file is required (iam.dev-generate-key only for development)");
        }
        log.warn("Generating a temporary signing key: tokens become invalid after restart");
        return new JWKSet(new RSAKeyGenerator(2048).keyID("dev-" + System.currentTimeMillis()).generate());
    }

    @Bean
    RSAKey iamSigningKey(JWKSet iamKeySet, IamProperties props) {
        RSAKey key = props.signingKid() == null || props.signingKid().isBlank()
                ? (RSAKey) iamKeySet.getKeys().get(0)
                : (RSAKey) iamKeySet.getKeyByKeyId(props.signingKid().trim());
        if (key == null) {
            throw new IllegalStateException("iam.signing-kid not found in the signing key file: " + props.signingKid());
        }
        log.info("Signing tokens with kid {} ({} key(s) published)", key.getKeyID(), iamKeySet.getKeys().size());
        return key;
    }

    /** JWKS 中公布的公钥（全部密钥）。 */
    @Bean
    JWKSet iamPublicKeys(JWKSet iamKeySet) {
        return iamKeySet.toPublicJWKSet();
    }

    @Bean
    TokenSigner tokenSigner(RSAKey iamSigningKey) {
        return new TokenSigner(iamSigningKey);
    }

    /** 本服务直接使用本地公钥校验令牌，不经过网络。 */
    @Bean
    JwksSource localJwksSource(JWKSet iamPublicKeys) {
        return new JwksSource() {
            @Override
            public JWKSet current() {
                return iamPublicKeys;
            }

            @Override
            public JWKSet refresh() {
                return iamPublicKeys;
            }
        };
    }

    @Bean
    FieldCipher fieldCipher(IamProperties props) {
        Map<Integer, byte[]> keys = new LinkedHashMap<>();
        if (props.fieldKeys() == null || props.fieldKeys().isBlank()) {
            if (!props.devGenerateKey()) {
                throw new IllegalStateException("iam.field-keys is required");
            }
            byte[] k = new byte[32];
            new SecureRandom().nextBytes(k);
            keys.put(1, k);
        } else {
            for (String part : props.fieldKeys().split(",")) {
                String[] kv = part.trim().split(":", 2);
                keys.put(Integer.parseInt(kv[0]), Base64.getDecoder().decode(kv[1]));
            }
        }
        return new AesGcmFieldCipher(keys, keys.keySet().iterator().next());
    }

    @Bean
    PasswordHasher passwordHasher() {
        return new BcryptPasswordHasher();
    }
}
