package com.basira.source.text;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;

/** 内容指纹（《信源服务详细设计》3.1）。 */
public final class Fingerprints {

    private Fingerprints() {
    }

    /** 完全重复：SHA-256（规范化后的标题 + 换行 + 正文）。规范化：小写、合并空白。 */
    public static String contentHash(String title, String body) {
        return sha256(canonical(title) + "\n" + canonical(body));
    }

    public static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String canonical(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    /**
     * SimHash（64 位）：特征为字符 3-gram（对中文、阿拉伯文等不依赖分词）。
     * 转载、小幅改写的文章汉明距离很小。
     */
    public static long simhash(String text) {
        String t = canonical(text).replaceAll("[\\p{P}\\p{S}]", "");
        int[] v = new int[64];
        int[] cps = t.codePoints().toArray();
        if (cps.length == 0) {
            return 0;
        }
        int n = Math.min(3, cps.length);
        for (int i = 0; i + n <= cps.length; i++) {
            long h = fnv1a64(new String(cps, i, n));
            for (int b = 0; b < 64; b++) {
                v[b] += ((h >>> b) & 1) == 1 ? 1 : -1;
            }
        }
        long out = 0;
        for (int b = 0; b < 64; b++) {
            if (v[b] > 0) {
                out |= 1L << b;
            }
        }
        return out;
    }

    public static int hamming(long a, long b) {
        return Long.bitCount(a ^ b);
    }

    /** 64 位分成 4 段，每段 16 位。汉明距离不超过 3 时至少一段完全相同。 */
    public static int band(long simhash, int i) {
        return (int) ((simhash >>> (16 * i)) & 0xFFFF);
    }

    private static long fnv1a64(String s) {
        long h = 0xcbf29ce484222325L;
        for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
            h ^= b & 0xff;
            h *= 0x100000001b3L;
        }
        // 再混合一次，改善低位分布
        h ^= h >>> 33;
        h *= 0xff51afd7ed558ccdL;
        h ^= h >>> 33;
        return h;
    }
}
