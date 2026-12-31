package com.basira.audit.store;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;

/** 对象存储（MinIO，S3 协议，路径风格）：上传导出文件和锚点副本、生成下载地址。 */
public class ObjectStore {

    private final URI endpoint;
    private final URI publicEndpoint;
    private final SigV4 signer;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public ObjectStore(String endpoint, String publicEndpoint, String region, String accessKey, String secretKey, Clock clock) {
        this.endpoint = URI.create(strip(endpoint));
        this.publicEndpoint = URI.create(strip(publicEndpoint == null || publicEndpoint.isBlank() ? endpoint : publicEndpoint));
        this.signer = new SigV4(accessKey, secretKey, region);
        this.clock = clock;
    }

    public void put(String bucket, String key, Path file, String contentType) throws IOException {
        put(bucket, key, HttpRequest.BodyPublishers.ofFile(file), contentType);
    }

    public void put(String bucket, String key, byte[] body, String contentType) throws IOException {
        put(bucket, key, HttpRequest.BodyPublishers.ofByteArray(body), contentType);
    }

    /**
     * 写入并设置对象锁定（合规模式，到期前任何人都不能删除或覆盖）。存储桶须在创建时开启对象锁定。
     */
    public void putLocked(String bucket, String key, Path file, String contentType, java.time.Instant retainUntil)
            throws IOException {
        put(bucket, key, HttpRequest.BodyPublishers.ofFile(file), contentType, Map.of(
                "x-amz-object-lock-mode", "COMPLIANCE",
                "x-amz-object-lock-retain-until-date", java.time.format.DateTimeFormatter.ISO_INSTANT.format(
                        retainUntil.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))));
    }

    public void putLocked(String bucket, String key, byte[] body, String contentType, java.time.Instant retainUntil)
            throws IOException {
        put(bucket, key, HttpRequest.BodyPublishers.ofByteArray(body), contentType, Map.of(
                "x-amz-object-lock-mode", "COMPLIANCE",
                "x-amz-object-lock-retain-until-date", java.time.format.DateTimeFormatter.ISO_INSTANT.format(
                        retainUntil.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))));
    }

    /** 下载到文件。 */
    public void get(String bucket, String key, Path target) throws IOException {
        URI raw = raw(endpoint, bucket, key);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(endpoint + "/" + bucket + "/" + SigV4.encodePath(key)))
                .timeout(Duration.ofMinutes(10)).GET();
        signer.headers("GET", raw, clock.instant()).forEach(b::header);
        try {
            HttpResponse<Path> r = http.send(b.build(), HttpResponse.BodyHandlers.ofFile(target));
            if (r.statusCode() / 100 != 2) {
                throw new IOException("Object store GET returned " + r.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private void put(String bucket, String key, HttpRequest.BodyPublisher body, String contentType) throws IOException {
        put(bucket, key, body, contentType, Map.of());
    }

    private void put(String bucket, String key, HttpRequest.BodyPublisher body, String contentType,
                     Map<String, String> extra) throws IOException {
        URI raw = raw(endpoint, bucket, key);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(endpoint + "/" + bucket + "/" + SigV4.encodePath(key)))
                .timeout(Duration.ofMinutes(10)).header("Content-Type", contentType).PUT(body);
        signer.headers("PUT", raw, clock.instant(), extra).forEach(b::header);
        try {
            HttpResponse<Void> r = http.send(b.build(), HttpResponse.BodyHandlers.discarding());
            if (r.statusCode() / 100 != 2) {
                throw new IOException("Object store PUT returned " + r.statusCode());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    public URI presignGet(String bucket, String key, Duration ttl) {
        return signer.presign("GET", raw(publicEndpoint, bucket, key), clock.instant(), ttl);
    }

    private static URI raw(URI base, String bucket, String key) {
        try {
            return new URI(base.getScheme(), base.getRawAuthority(), "/" + bucket + "/" + key, null, null);
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String strip(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
