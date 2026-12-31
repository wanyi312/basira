package com.basira.sdk.core.crypto;

/** 口令哈希。实现集中在 SDK，以后改用国密算法时只替换实现。 */
public interface PasswordHasher {

    String hash(CharSequence rawPassword);

    boolean matches(CharSequence rawPassword, String hash);
}
