package com.basira.iam.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param signingKeyFile 签名私钥文件路径：单个 JWK 或 JWK Set（轮换期间新旧密钥并存）
 * @param signingKid     签名使用的密钥 kid；为空时用文件中的第一个
 * @param devGenerateKey 没有私钥文件时自动生成（仅开发和测试）
 * @param fieldKeys      字段加密密钥，格式 {@code 1:<base64>,2:<base64>}，第一个为当前密钥
 * @param accessTokenTtl 访问令牌有效期
 * @param serviceTokenTtl 服务令牌有效期
 */
@ConfigurationProperties(prefix = "iam")
public record IamProperties(
        String signingKeyFile,
        String signingKid,
        boolean devGenerateKey,
        String fieldKeys,
        Duration accessTokenTtl,
        Duration serviceTokenTtl,
        Duration ticketTtl) {

    public IamProperties {
        accessTokenTtl = accessTokenTtl == null ? Duration.ofMinutes(15) : accessTokenTtl;
        serviceTokenTtl = serviceTokenTtl == null ? Duration.ofMinutes(30) : serviceTokenTtl;
        ticketTtl = ticketTtl == null ? Duration.ofMinutes(5) : ticketTtl;
    }
}
