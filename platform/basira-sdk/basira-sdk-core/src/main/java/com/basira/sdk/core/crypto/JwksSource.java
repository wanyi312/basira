package com.basira.sdk.core.crypto;

import com.nimbusds.jose.jwk.JWKSet;

/** 令牌校验公钥的来源。遇到未知 kid 时调用 {@link #refresh()} 立即重新获取一次。 */
public interface JwksSource {

    JWKSet current();

    JWKSet refresh();
}
