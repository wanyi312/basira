package com.basira.audit.store;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * AWS 签名第 4 版（S3 / MinIO）。只实现本服务用到的两种：预签名地址（签名放在查询参数中，只签 host），
 * 以及服务端请求的 Authorization 头（不签请求体，{@code UNSIGNED-PAYLOAD}）。
 */
public final class SigV4 {

    public static final String UNSIGNED = "UNSIGNED-PAYLOAD";
    private static final String ALG = "AWS4-HMAC-SHA256";
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final String accessKey;
    private final String secretKey;
    private final String region;

    public SigV4(String accessKey, String secretKey, String region) {
        this.accessKey = accessKey;
        this.secretKey = secretKey;
        this.region = region;
    }

    /** 预签名地址。{@code url} 的路径必须是未编码的原始对象路径。 */
    public URI presign(String method, URI url, Instant now, Duration expires) {
        String amzDate = AMZ_DATE.format(now);
        String scope = DAY.format(now) + "/" + region + "/s3/aws4_request";
        Map<String, String> q = new TreeMap<>();
        q.put("X-Amz-Algorithm", ALG);
        q.put("X-Amz-Credential", accessKey + "/" + scope);
        q.put("X-Amz-Date", amzDate);
        q.put("X-Amz-Expires", String.valueOf(expires.toSeconds()));
        q.put("X-Amz-SignedHeaders", "host");
        String query = canonicalQuery(q);
        String canonical = method + "\n" + encodePath(url.getPath()) + "\n" + query + "\nhost:" + host(url) + "\n\nhost\n" + UNSIGNED;
        String signature = sign(now, scope, amzDate, canonical);
        return URI.create(url.getScheme() + "://" + url.getRawAuthority() + encodePath(url.getPath()) + "?" + query
                + "&X-Amz-Signature=" + signature);
    }

    /** 服务端请求要带的请求头（Host 由 HTTP 客户端自动发送）。 */
    public Map<String, String> headers(String method, URI url, Instant now) {
        return headers(method, url, now, Map.of());
    }

    /** 同上，并签入额外的 {@code x-amz-*} 请求头（如对象锁定），名称须为小写。 */
    public Map<String, String> headers(String method, URI url, Instant now, Map<String, String> extra) {
        String amzDate = AMZ_DATE.format(now);
        String scope = DAY.format(now) + "/" + region + "/s3/aws4_request";
        java.util.TreeMap<String, String> all = new java.util.TreeMap<>(extra);
        all.put("host", host(url));
        all.put("x-amz-content-sha256", UNSIGNED);
        all.put("x-amz-date", amzDate);
        String signed = String.join(";", all.keySet());
        StringBuilder headerBlock = new StringBuilder();
        all.forEach((k, v) -> headerBlock.append(k).append(':').append(v.trim()).append('\n'));
        String canonical = method + "\n" + encodePath(url.getPath()) + "\n\n" + headerBlock + "\n"
                + signed + "\n" + UNSIGNED;
        String signature = sign(now, scope, amzDate, canonical);
        Map<String, String> h = new LinkedHashMap<>(extra);
        h.put("x-amz-date", amzDate);
        h.put("x-amz-content-sha256", UNSIGNED);
        h.put("Authorization", ALG + " Credential=" + accessKey + "/" + scope + ", SignedHeaders=" + signed
                + ", Signature=" + signature);
        return h;
    }

    private String sign(Instant now, String scope, String amzDate, String canonical) {
        String toSign = ALG + "\n" + amzDate + "\n" + scope + "\n" + HexFormat.of().formatHex(sha256(canonical));
        byte[] k = hmac(("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), DAY.format(now));
        k = hmac(k, region);
        k = hmac(k, "s3");
        k = hmac(k, "aws4_request");
        return HexFormat.of().formatHex(hmac(k, toSign));
    }

    static String host(URI url) {
        int port = url.getPort();
        boolean dflt = port < 0 || ("http".equals(url.getScheme()) && port == 80) || ("https".equals(url.getScheme()) && port == 443);
        return dflt ? url.getHost() : url.getHost() + ":" + port;
    }

    private static String canonicalQuery(Map<String, String> sorted) {
        StringBuilder b = new StringBuilder();
        sorted.forEach((k, v) -> b.append(b.isEmpty() ? "" : "&").append(encode(k)).append('=').append(encode(v)));
        return b.toString();
    }

    static String encodePath(String path) {
        return java.util.Arrays.stream(path.split("/", -1)).map(SigV4::encode)
                .collect(java.util.stream.Collectors.joining("/"));
    }

    static String encode(String s) {
        StringBuilder b = new StringBuilder();
        for (byte x : s.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (x & 0xff);
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_' || c == '.' || c == '~') {
                b.append(c);
            } else {
                b.append('%').append(String.format("%02X", x & 0xff));
            }
        }
        return b.toString();
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
