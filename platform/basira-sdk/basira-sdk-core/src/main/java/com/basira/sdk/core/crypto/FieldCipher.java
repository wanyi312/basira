package com.basira.sdk.core.crypto;

/** 敏感字段加密（手机号、TOTP 种子等）。密文中带密钥编号，支持密钥轮换后仍能解密旧数据。 */
public interface FieldCipher {

    byte[] encrypt(byte[] plaintext);

    byte[] decrypt(byte[] ciphertext);

    /** 密文是否由当前密钥加密（否则应重新加密，见密钥轮换）。 */
    boolean isCurrent(byte[] ciphertext);

    /** 当前加密使用的密钥编号（密文第一个字节）。 */
    int currentKeyId();
}
