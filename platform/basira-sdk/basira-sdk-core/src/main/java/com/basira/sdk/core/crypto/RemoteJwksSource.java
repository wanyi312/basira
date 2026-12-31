package com.basira.sdk.core.crypto;

import com.nimbusds.jose.jwk.JWKSet;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * 从账号权限服务的 {@code /.well-known/jwks.json} 获取公钥，本地缓存（默认 10 分钟）。
 * 两次拉取至少间隔 30 秒（无论成功与否）：带随机 kid 的伪造令牌不能借此让每个请求都去拉取公钥，
 * 账号权限服务不可用时请求也不会每次都等待拉取超时。
 */
public final class RemoteJwksSource implements JwksSource {

    private final URI uri;
    private final Duration ttl;
    private final Clock clock;
    private final HttpClient http;
    private volatile JWKSet cached;
    private volatile Instant fetchedAt = Instant.EPOCH;
    private volatile Instant attemptedAt = Instant.EPOCH;

    static final Duration MIN_INTERVAL = Duration.ofSeconds(30);
    /** 还没有拿到过公钥时，失败后 5 秒内直接报错，不再等待超时。 */
    static final Duration RETRY_WHEN_EMPTY = Duration.ofSeconds(5);

    public RemoteJwksSource(URI uri) {
        this(uri, Duration.ofMinutes(10), Clock.systemUTC());
    }

    public RemoteJwksSource(URI uri, Duration ttl, Clock clock) {
        this.uri = uri;
        this.ttl = ttl;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    @Override
    public JWKSet current() {
        JWKSet set = cached;
        if (set == null || clock.instant().isAfter(fetchedAt.plus(ttl))) {
            return refresh();
        }
        return set;
    }

    @Override
    public synchronized JWKSet refresh() {
        Instant now = clock.instant();
        if (cached != null && now.isBefore(attemptedAt.plus(MIN_INTERVAL))) {
            return cached;
        }
        if (cached == null && now.isBefore(attemptedAt.plus(RETRY_WHEN_EMPTY))) {
            throw new IllegalStateException("JWKS not loaded yet from " + uri);
        }
        attemptedAt = now;
        try {
            HttpResponse<String> resp = http.send(
                    HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("JWKS endpoint returned " + resp.statusCode());
            }
            cached = JWKSet.parse(resp.body());
            fetchedAt = clock.instant();
            return cached;
        } catch (Exception e) {
            if (cached != null) {
                return cached; // 拉取失败时继续使用旧公钥，避免账号权限服务短暂不可用导致全站 401
            }
            throw new IllegalStateException("Cannot load JWKS from " + uri, e);
        }
    }
}
