package com.basira.gateway.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** {@code basira.gateway.*}。路由表、限流参数、白名单放在 Nacos 配置中，见《API网关详细设计》第 2、3 章。 */
@ConfigurationProperties(prefix = "basira.gateway")
public class GatewayProperties {

    /** 令牌签发者，与账号权限服务一致。 */
    private String issuer = "basira-iam";
    /** 账号权限服务的公钥地址。 */
    private String jwksUri;
    /** 限流计数和令牌黑名单的存储：redis（生产）或 memory（仅测试和单机开发）。 */
    private String store = "redis";
    /** 审计事件的发送方式：kafka（生产）或 log（只写日志，测试用）。 */
    private String audit = "kafka";
    /** 入口 Nginx 所在的地址段。只有来自这些地址的 X-Forwarded-For 才被信任。 */
    private List<String> trustedProxies = new ArrayList<>();
    /** 前端页面的来源（scheme://host[:port]），用于刷新令牌接口的 CSRF 检查。 */
    private List<String> frontendOrigins = new ArrayList<>();
    private Duration defaultTimeout = Duration.ofSeconds(10);
    private final Cookie refreshCookie = new Cookie();
    private final Admin admin = new Admin();
    /** 服务简称 → 路由配置；外部路径为 /api/&lt;简称&gt;/... */
    private Map<String, Service> services = new LinkedHashMap<>();
    private List<RateLimit> rateLimits = new ArrayList<>();
    /**
     * 可热更新的配置文件（Kubernetes ConfigMap 挂载）：其中的 {@code basira.gateway.services}、{@code rate-limits}、
     * {@code admin} 在文件变化后自动生效，不用重启。为空时不检查。
     */
    private String dynamicConfig;
    private Duration dynamicConfigInterval = Duration.ofSeconds(10);

    public static class Cookie {
        private String name = "basira_rt";
        /** 只在本地 HTTP 调试时关闭。 */
        private boolean secure = true;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public boolean isSecure() { return secure; }
        public void setSecure(boolean secure) { this.secure = secure; }
    }

    public static class Admin {
        /** 管理类接口允许的来源网段，为空时不限制。 */
        private List<String> allowedCidrs = new ArrayList<>();
        /** 访问管理类接口至少要持有其中一个角色。 */
        private Set<String> roles = Set.of("SYS_ADMIN", "SEC_ADMIN", "SEC_AUDITOR", "ORG_ADMIN", "PUBLIC_CURATOR");

        public List<String> getAllowedCidrs() { return allowedCidrs; }
        public void setAllowedCidrs(List<String> allowedCidrs) { this.allowedCidrs = allowedCidrs; }
        public Set<String> getRoles() { return roles; }
        public void setRoles(Set<String> roles) { this.roles = roles; }
    }

    public static class Service {
        /** 下游地址，如 http://basira-biz:8082（Kubernetes Service 负责负载均衡）。 */
        private String uri;
        /** 不需要令牌的服务内路径。 */
        private List<String> publicPaths = new ArrayList<>();
        /** 工作台路径：需要令牌。 */
        private List<String> workbenchPaths = new ArrayList<>();
        /** 管理类路径：需要令牌，另做 IP 白名单和角色检查。 */
        private List<String> adminPaths = new ArrayList<>();
        /** 个别路径的超时（如 SSE 120 秒、态势总览 5 秒）。 */
        private List<Timeout> timeouts = new ArrayList<>();

        public String getUri() { return uri; }
        public void setUri(String uri) { this.uri = uri; }
        public List<String> getPublicPaths() { return publicPaths; }
        public void setPublicPaths(List<String> p) { this.publicPaths = p; }
        public List<String> getWorkbenchPaths() { return workbenchPaths; }
        public void setWorkbenchPaths(List<String> p) { this.workbenchPaths = p; }
        public List<String> getAdminPaths() { return adminPaths; }
        public void setAdminPaths(List<String> p) { this.adminPaths = p; }
        public List<Timeout> getTimeouts() { return timeouts; }
        public void setTimeouts(List<Timeout> timeouts) { this.timeouts = timeouts; }
    }

    public static class Timeout {
        private List<String> paths = new ArrayList<>();
        private Duration timeout;

        public List<String> getPaths() { return paths; }
        public void setPaths(List<String> paths) { this.paths = paths; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration timeout) { this.timeout = timeout; }
    }

    /** 一条限流规则。所有匹配的规则都生效。 */
    public static class RateLimit {
        public enum Key { IP, ACCOUNT, ORG }

        private String name;
        private Key key = Key.ACCOUNT;
        /** 外部路径（含 /api/&lt;服务&gt; 前缀）。 */
        private List<String> paths = new ArrayList<>();
        /** 为空时不限方法。 */
        private List<String> methods = new ArrayList<>();
        /** 不计入本规则的路径（例如地图瓦片另有规则）。 */
        private List<String> excludePaths = new ArrayList<>();
        /** 每个周期允许的请求数。 */
        private int rate;
        private Duration period = Duration.ofSeconds(1);
        /** 允许的突发请求数。 */
        private int burst;
        /** 超出时返回的错误码编号：1 普通、2 组织、3 高成本接口。 */
        private int code = 1;

        public String getName() { return name; }
        public void setName(String name) { this.name = name; }
        public Key getKey() { return key; }
        public void setKey(Key key) { this.key = key; }
        public List<String> getPaths() { return paths; }
        public void setPaths(List<String> paths) { this.paths = paths; }
        public List<String> getMethods() { return methods; }
        public void setMethods(List<String> methods) { this.methods = methods; }
        public List<String> getExcludePaths() { return excludePaths; }
        public void setExcludePaths(List<String> excludePaths) { this.excludePaths = excludePaths; }
        public int getRate() { return rate; }
        public void setRate(int rate) { this.rate = rate; }
        public Duration getPeriod() { return period; }
        public void setPeriod(Duration period) { this.period = period; }
        public int getBurst() { return burst; }
        public void setBurst(int burst) { this.burst = burst; }
        public int getCode() { return code; }
        public void setCode(int code) { this.code = code; }
    }

    public String getIssuer() { return issuer; }
    public void setIssuer(String issuer) { this.issuer = issuer; }
    public String getJwksUri() { return jwksUri; }
    public void setJwksUri(String jwksUri) { this.jwksUri = jwksUri; }
    public String getStore() { return store; }
    public void setStore(String store) { this.store = store; }
    public String getAudit() { return audit; }
    public void setAudit(String audit) { this.audit = audit; }
    public List<String> getTrustedProxies() { return trustedProxies; }
    public void setTrustedProxies(List<String> trustedProxies) { this.trustedProxies = trustedProxies; }
    public List<String> getFrontendOrigins() { return frontendOrigins; }
    public void setFrontendOrigins(List<String> frontendOrigins) { this.frontendOrigins = frontendOrigins; }
    public Duration getDefaultTimeout() { return defaultTimeout; }
    public void setDefaultTimeout(Duration defaultTimeout) { this.defaultTimeout = defaultTimeout; }
    public Cookie getRefreshCookie() { return refreshCookie; }
    public Admin getAdmin() { return admin; }
    public Map<String, Service> getServices() { return services; }
    public void setServices(Map<String, Service> services) { this.services = services; }
    public String getDynamicConfig() { return dynamicConfig; }
    public void setDynamicConfig(String dynamicConfig) { this.dynamicConfig = dynamicConfig; }
    public Duration getDynamicConfigInterval() { return dynamicConfigInterval; }
    public void setDynamicConfigInterval(Duration d) { this.dynamicConfigInterval = d; }
    public List<RateLimit> getRateLimits() { return rateLimits; }
    public void setRateLimits(List<RateLimit> rateLimits) { this.rateLimits = rateLimits; }
}
