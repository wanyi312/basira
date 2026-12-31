package com.basira.data.blob;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.util.OptionalLong;

/**
 * S3 协议的对象存储客户端（路径风格：{@code <endpoint>/<bucket>/<key>}，MinIO 默认如此）。
 * 服务端加密由 MinIO 的存储桶策略配置（SSE-KMS / SSE-S3），客户端不需要额外请求头。
 */
public class S3BlobStore implements BlobStore {

    private final URI endpoint;
    private final URI publicEndpoint;
    private final String bucket;
    private final SigV4 signer;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    /**
     * @param endpoint       本服务访问对象存储的地址
     * @param publicEndpoint 写进给浏览器的预签名地址的地址（为空时与 endpoint 相同）；给集群内服务的地址用 endpoint
     */
    public S3BlobStore(String endpoint, String publicEndpoint, String bucket, String region, String accessKey,
                       String secretKey, Clock clock) {
        this.endpoint = URI.create(strip(endpoint));
        this.publicEndpoint = URI.create(strip(publicEndpoint == null || publicEndpoint.isBlank() ? endpoint : publicEndpoint));
        this.bucket = bucket;
        this.signer = new SigV4(accessKey, secretKey, region);
        this.clock = clock;
    }

    private static String strip(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    private URI url(URI base, String key) {
        // 路径不编码，由签名器统一编码
        return URI.create(base + "/" + bucket + "/" + SigV4.encodePath(key)).normalize();
    }

    private URI raw(URI base, String key) {
        try {
            return new URI(base.getScheme(), base.getRawAuthority(), "/" + bucket + "/" + key, null, null);
        } catch (java.net.URISyntaxException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override
    public URI presignPut(String key, Duration ttl, Audience audience) {
        return signer.presign("PUT", raw(base(audience), key), clock.instant(), ttl);
    }

    @Override
    public URI presignGet(String key, Duration ttl, Audience audience) {
        return signer.presign("GET", raw(base(audience), key), clock.instant(), ttl);
    }

    private URI base(Audience audience) {
        return audience == Audience.INTERNAL ? endpoint : publicEndpoint;
    }

    @Override
    public OptionalLong size(String key) throws IOException {
        HttpResponse<Void> r = send("HEAD", key, HttpResponse.BodyHandlers.discarding());
        if (r.statusCode() == 404) {
            return OptionalLong.empty();
        }
        check(r.statusCode(), "HEAD");
        return OptionalLong.of(r.headers().firstValueAsLong("Content-Length").orElse(0));
    }

    @Override
    public InputStream open(String key) throws IOException {
        HttpResponse<InputStream> r = send("GET", key, HttpResponse.BodyHandlers.ofInputStream());
        if (r.statusCode() / 100 != 2) {
            r.body().close();
            check(r.statusCode(), "GET");
        }
        return r.body();
    }

    @Override
    public void delete(String key) throws IOException {
        HttpResponse<Void> r = send("DELETE", key, HttpResponse.BodyHandlers.discarding());
        if (r.statusCode() != 404) {
            check(r.statusCode(), "DELETE");
        }
    }

    private <T> HttpResponse<T> send(String method, String key, HttpResponse.BodyHandler<T> handler) throws IOException {
        URI u = raw(endpoint, key);
        HttpRequest.Builder b = HttpRequest.newBuilder(url(endpoint, key)).timeout(Duration.ofMinutes(5))
                .method(method, HttpRequest.BodyPublishers.noBody());
        signer.headers(method, u, clock.instant()).forEach(b::header);
        try {
            return http.send(b.build(), handler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    private static void check(int status, String op) throws IOException {
        if (status / 100 != 2) {
            throw new IOException("Object store " + op + " returned " + status);
        }
    }
}
