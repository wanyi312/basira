package com.basira.sdk.core.id;

import java.security.SecureRandom;
import java.time.Clock;

/**
 * 生成带前缀的 ULID 风格 ID，例如 {@code ACC-01JF8ZQ3M2X7...}。
 * 26 位 Crockford Base32：前 10 位为毫秒时间戳，后 16 位为随机数。按字典序大致等于时间序，适合做主键。
 */
public final class Ids {

    private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static volatile Clock clock = Clock.systemUTC();

    private Ids() {
    }

    /** 不带前缀的 26 位 ID。 */
    public static String ulid() {
        char[] out = new char[26];
        long time = clock.millis();
        for (int i = 9; i >= 0; i--) {
            out[i] = ALPHABET[(int) (time & 31)];
            time >>>= 5;
        }
        byte[] rnd = new byte[10];
        RANDOM.nextBytes(rnd);
        // 80 位随机数 → 16 个 5 位字符
        long hi = 0;
        for (int i = 0; i < 5; i++) {
            hi = (hi << 8) | (rnd[i] & 0xFF);
        }
        long lo = 0;
        for (int i = 5; i < 10; i++) {
            lo = (lo << 8) | (rnd[i] & 0xFF);
        }
        for (int i = 17; i >= 10; i--) {
            out[i] = ALPHABET[(int) (hi & 31)];
            hi >>>= 5;
        }
        for (int i = 25; i >= 18; i--) {
            out[i] = ALPHABET[(int) (lo & 31)];
            lo >>>= 5;
        }
        return new String(out);
    }

    /** 带前缀的 ID，前缀为 2–4 位大写字母，例如 {@code next("ACC")}。 */
    public static String next(String prefix) {
        if (prefix == null || !prefix.matches("[A-Z]{2,4}")) {
            throw new IllegalArgumentException("ID prefix must be 2-4 upper-case letters: " + prefix);
        }
        return prefix + "-" + ulid();
    }

    static void useClock(Clock testClock) {
        clock = testClock;
    }
}
