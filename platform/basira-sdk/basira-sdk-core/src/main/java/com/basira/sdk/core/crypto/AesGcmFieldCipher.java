package com.basira.sdk.core.crypto;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Map;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * AES-256-GCM 字段加密。密文格式：{@code [1 字节密钥编号][12 字节 IV][密文 + 16 字节认证标签]}。
 * 加密使用当前密钥；解密按密文中的编号选择密钥，因此轮换密钥后旧数据仍可解密。
 */
public final class AesGcmFieldCipher implements FieldCipher {

    private static final int IV_LENGTH = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Map<Integer, SecretKey> keys;
    private final int currentKeyId;

    /**
     * @param keys         密钥编号（0–255）→ 32 字节密钥
     * @param currentKeyId 加密使用的密钥编号
     */
    public AesGcmFieldCipher(Map<Integer, byte[]> keys, int currentKeyId) {
        if (!keys.containsKey(currentKeyId)) {
            throw new IllegalArgumentException("Current key id not present: " + currentKeyId);
        }
        this.keys = keys.entrySet().stream().collect(java.util.stream.Collectors.toUnmodifiableMap(
                e -> checkId(e.getKey()), e -> toKey(e.getValue())));
        this.currentKeyId = currentKeyId;
    }

    @Override
    public byte[] encrypt(byte[] plaintext) {
        byte[] iv = new byte[IV_LENGTH];
        RANDOM.nextBytes(iv);
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, keys.get(currentKeyId), new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(new byte[]{(byte) currentKeyId});
            byte[] ct = c.doFinal(plaintext);
            return ByteBuffer.allocate(1 + IV_LENGTH + ct.length).put((byte) currentKeyId).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Encryption failed", e);
        }
    }

    @Override
    public byte[] decrypt(byte[] ciphertext) {
        if (ciphertext == null || ciphertext.length < 1 + IV_LENGTH + TAG_BITS / 8) {
            throw new IllegalArgumentException("Ciphertext too short");
        }
        int keyId = ciphertext[0] & 0xFF;
        SecretKey key = keys.get(keyId);
        if (key == null) {
            throw new IllegalStateException("Unknown key id: " + keyId);
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, ciphertext, 1, IV_LENGTH));
            c.updateAAD(new byte[]{(byte) keyId});
            return c.doFinal(ciphertext, 1 + IV_LENGTH, ciphertext.length - 1 - IV_LENGTH);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Decryption failed (tampered data or wrong key)", e);
        }
    }

    @Override
    public int currentKeyId() {
        return currentKeyId;
    }

    @Override
    public boolean isCurrent(byte[] ciphertext) {
        return ciphertext != null && ciphertext.length > 0 && (ciphertext[0] & 0xFF) == currentKeyId;
    }

    private static int checkId(int id) {
        if (id < 0 || id > 255) {
            throw new IllegalArgumentException("Key id must be 0-255: " + id);
        }
        return id;
    }

    private static SecretKey toKey(byte[] raw) {
        if (raw == null || raw.length != 32) {
            throw new IllegalArgumentException("AES-256 key must be 32 bytes");
        }
        return new SecretKeySpec(raw, "AES");
    }
}
