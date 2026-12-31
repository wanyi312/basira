package com.basira.sdk.starter;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code basira.*} 配置项。 */
@ConfigurationProperties(prefix = "basira")
public class BasiraProperties {

    /** 本服务名称，用于事件 producer、审计 service、服务令牌主体。 */
    private String serviceName;
    private final Iam iam = new Iam();
    private final Security security = new Security();
    private final Data data = new Data();
    private final Outbox outbox = new Outbox();

    public static class Iam {
        /** 令牌签发者。 */
        private String issuer = "basira-iam";
        /** 账号权限服务的公钥地址。不配置时使用 {@code <base-uri>/.well-known/jwks.json}。 */
        private String jwksUri;
        /**
         * 账号权限服务的地址，如 {@code http://basira-iam:8081}。配置后启用远程的权限快照、授权版本查询、服务令牌和权限点注册；
         * 账号权限服务自身不配置（它使用本地实现）。
         */
        private String baseUri;
        /** 服务令牌的客户端 ID，默认为 {@code basira.service-name}。 */
        private String clientId;
        /** 服务令牌的客户端密钥，从密钥文件或环境变量注入，不写在配置文件中。 */
        private String clientSecret;
        private Duration timeout = Duration.ofSeconds(3);
        /** 权限快照的定时拉取间隔（另外在收到变更事件时立即拉取）。 */
        private Duration snapshotRefreshInterval = Duration.ofSeconds(30);
        /** 授权版本的缓存时间（另外在收到变更事件时立即清除）。 */
        private Duration authzCacheTtl = Duration.ofSeconds(60);
        /** 账号权限服务不可用时，过期的授权版本缓存还可以继续使用多久。 */
        private Duration authzStaleGrace = Duration.ofMinutes(5);

        public String getIssuer() { return issuer; }
        public void setIssuer(String issuer) { this.issuer = issuer; }
        public String getJwksUri() { return jwksUri; }
        public void setJwksUri(String jwksUri) { this.jwksUri = jwksUri; }
        public String getBaseUri() { return baseUri; }
        public void setBaseUri(String baseUri) { this.baseUri = baseUri; }
        public String getClientId() { return clientId; }
        public void setClientId(String clientId) { this.clientId = clientId; }
        public String getClientSecret() { return clientSecret; }
        public void setClientSecret(String clientSecret) { this.clientSecret = clientSecret; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration timeout) { this.timeout = timeout; }
        public Duration getSnapshotRefreshInterval() { return snapshotRefreshInterval; }
        public void setSnapshotRefreshInterval(Duration d) { this.snapshotRefreshInterval = d; }
        public Duration getAuthzCacheTtl() { return authzCacheTtl; }
        public void setAuthzCacheTtl(Duration authzCacheTtl) { this.authzCacheTtl = authzCacheTtl; }
        public Duration getAuthzStaleGrace() { return authzStaleGrace; }
        public void setAuthzStaleGrace(Duration authzStaleGrace) { this.authzStaleGrace = authzStaleGrace; }
    }

    public static class Security {
        /** 不需要令牌的路径（Ant 风格），例如登录、JWKS、健康检查。 */
        private List<String> publicPaths = new ArrayList<>(List.of("/actuator/health/**", "/actuator/prometheus"));
        /** 不需要 Idempotency-Key 的写接口路径。 */
        private List<String> idempotencyExemptPaths = new ArrayList<>();

        public List<String> getPublicPaths() { return publicPaths; }
        public void setPublicPaths(List<String> publicPaths) { this.publicPaths = publicPaths; }
        public List<String> getIdempotencyExemptPaths() { return idempotencyExemptPaths; }
        public void setIdempotencyExemptPaths(List<String> p) { this.idempotencyExemptPaths = p; }
    }

    public static class Data {
        /** 是否在取连接时设置行级安全所需的会话变量。只有不使用组织隔离表的服务才可以关闭。 */
        private boolean rls = true;

        public boolean isRls() { return rls; }
        public void setRls(boolean rls) { this.rls = rls; }
    }

    public static class Outbox {
        private boolean relayEnabled = true;
        private Duration relayInterval = Duration.ofMillis(500);
        private int batchSize = 100;
        private int maxAttempts = 10;
        private Duration retention = Duration.ofDays(7);

        public boolean isRelayEnabled() { return relayEnabled; }
        public void setRelayEnabled(boolean relayEnabled) { this.relayEnabled = relayEnabled; }
        public Duration getRelayInterval() { return relayInterval; }
        public void setRelayInterval(Duration relayInterval) { this.relayInterval = relayInterval; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int batchSize) { this.batchSize = batchSize; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int maxAttempts) { this.maxAttempts = maxAttempts; }
        public Duration getRetention() { return retention; }
        public void setRetention(Duration retention) { this.retention = retention; }
    }

    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }
    public Iam getIam() { return iam; }
    public Security getSecurity() { return security; }
    public Data getData() { return data; }
    public Outbox getOutbox() { return outbox; }

    String requireServiceName() {
        if (serviceName == null || serviceName.isBlank()) {
            throw new IllegalStateException("basira.service-name must be configured");
        }
        return serviceName;
    }
}
