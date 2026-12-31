package com.basira.sdk.core.crypto;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/** bcrypt 口令哈希（自带随机盐）。强度 12 在普通服务器上约 250ms 一次，既可接受又能拖慢暴力破解。 */
public final class BcryptPasswordHasher implements PasswordHasher {

    private final BCryptPasswordEncoder encoder;

    public BcryptPasswordHasher() {
        this(12);
    }

    public BcryptPasswordHasher(int strength) {
        this.encoder = new BCryptPasswordEncoder(strength);
    }

    @Override
    public String hash(CharSequence rawPassword) {
        return encoder.encode(rawPassword);
    }

    @Override
    public boolean matches(CharSequence rawPassword, String hash) {
        return hash != null && encoder.matches(rawPassword, hash);
    }
}
