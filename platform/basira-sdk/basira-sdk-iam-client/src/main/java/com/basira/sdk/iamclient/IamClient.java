package com.basira.sdk.iamclient;

import com.basira.sdk.security.PermissionDeclaration;
import com.basira.sdk.security.PermissionSnapshot;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * 账号权限服务内部接口（{@code /internal/**}）的 HTTP 客户端。不依赖 Spring，网关等非 Servlet 程序也可以使用。
 * 除换取服务令牌外，每个方法都需要传入服务令牌；令牌的获取和续期由 {@link ServiceTokenProvider} 负责。
 */
public class IamClient {

    public record ServiceToken(String token, Instant expiresAt) {
    }

    /** 账号的基本信息（{@code GET /internal/accounts}），只包含状态正常的账号。 */
    public record AccountInfo(String id, String orgId, String employeeNo, String displayName) {
    }

    /** @param status ACTIVE、LOCKED、DISABLED，账号不存在时为 NOT_FOUND */
    public record AuthzState(int authzVersion, String status) {
    }

    private static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
            .setSerializationInclusion(JsonInclude.Include.NON_NULL)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private final URI base;
    private final HttpClient http;
    private final Duration timeout;

    public IamClient(URI base, Duration timeout) {
        String b = base.toString();
        this.base = URI.create(b.endsWith("/") ? b : b + "/");
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout).build();
    }

    /** 用客户端凭据换取服务令牌（{@code POST /internal/service-token}）。 */
    public ServiceToken fetchServiceToken(String clientId, String clientSecret) {
        JsonNode data = send("POST", "internal/service-token", null,
                Map.of("client_id", clientId, "client_secret", clientSecret));
        return new ServiceToken(data.path("token").asText(), Instant.parse(data.path("expires_at").asText()));
    }

    /** 拉取权限快照；本地版本已是最新时返回 null。 */
    public PermissionSnapshot permissionSnapshot(long sinceVersion, String serviceToken) {
        JsonNode data = send("GET", "internal/permission-snapshot?since_version=" + sinceVersion, serviceToken, null);
        return data == null || data.isNull() ? null : convert(data, PermissionSnapshot.class);
    }

    public AuthzState authz(String accountId, String serviceToken) {
        JsonNode data = send("GET", "internal/accounts/" + URLEncoder.encode(accountId, StandardCharsets.UTF_8)
                + "/authz", serviceToken, null);
        return new AuthzState(data.path("authz_version").asInt(-1), data.path("status").asText("NOT_FOUND"));
    }

    public record OrgInfo(String id, String type, String name) {
    }

    /** 状态正常的租户组织和 PUBLIC。 */
    public List<OrgInfo> orgs(String serviceToken) {
        List<OrgInfo> out = new java.util.ArrayList<>();
        JsonNode data = send("GET", "internal/orgs", serviceToken, null);
        if (data != null) {
            data.forEach(n -> out.add(convert(n, OrgInfo.class)));
        }
        return out;
    }

    /** 某组织中状态正常的账号；{@code roleCode} 不为空时只返回持有该角色（编码）的账号。 */
    public List<AccountInfo> accounts(String orgId, String roleCode, String serviceToken) {
        String q = "internal/accounts?org_id=" + enc(orgId) + (roleCode == null ? "" : "&role_code=" + enc(roleCode));
        return accountList(send("GET", q, serviceToken, null));
    }

    /** 某组织中持有某角色、并（经任一角色）持有全部 {@code permissions} 的状态正常的账号。 */
    public List<AccountInfo> accounts(String orgId, String roleCode, java.util.Collection<String> permissions, String serviceToken) {
        String q = "internal/accounts?org_id=" + enc(orgId) + (roleCode == null ? "" : "&role_code=" + enc(roleCode))
                + (permissions == null || permissions.isEmpty() ? "" : "&permissions=" + enc(String.join(",", permissions)));
        return accountList(send("GET", q, serviceToken, null));
    }

    /** 角色信息（{@code GET /internal/roles}）：holders 为状态正常的持有人数，角色模板时为空。 */
    public record RoleInfo(String code, String status, List<String> permissions, Integer holders) {
    }

    /** 组织角色（{@code orgId} 为空时为角色模板）；不存在的编码不在结果中。 */
    public List<RoleInfo> roles(String orgId, java.util.Collection<String> codes, String serviceToken) {
        if (codes.isEmpty()) {
            return List.of();
        }
        String q = "internal/roles?codes=" + enc(String.join(",", codes)) + (orgId == null ? "" : "&org_id=" + enc(orgId));
        List<RoleInfo> out = new java.util.ArrayList<>();
        JsonNode data = send("GET", q, serviceToken, null);
        if (data != null) {
            data.forEach(n -> out.add(convert(n, RoleInfo.class)));
        }
        return out;
    }

    /** 按 ID 查询状态正常的账号；不存在或已停用、锁定的账号不在结果中。 */
    public List<AccountInfo> accountsByIds(java.util.Collection<String> ids, String serviceToken) {
        if (ids.isEmpty()) {
            return List.of();
        }
        return accountList(send("GET", "internal/accounts?ids=" + enc(String.join(",", ids)), serviceToken, null));
    }

    private static List<AccountInfo> accountList(JsonNode data) {
        List<AccountInfo> out = new java.util.ArrayList<>();
        if (data != null) {
            data.forEach(n -> out.add(convert(n, AccountInfo.class)));
        }
        return out;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }

    /** 注册本服务的权限点，返回注册后的快照版本。 */
    public long registerPermissions(List<PermissionDeclaration> permissions, String serviceToken) {
        JsonNode data = send("POST", "internal/permissions/register", serviceToken, Map.of("permissions", permissions));
        return data.path("snapshot_version").asLong();
    }

    private JsonNode send(String method, String path, String bearer, Object body) {
        HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout)
                .header("Accept", "application/json");
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        try {
            if (body != null) {
                b.header("Content-Type", "application/json")
                        .method(method, HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<byte[]> res = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            JsonNode root = res.body().length == 0 ? null : JSON.readTree(res.body());
            String code = root == null ? null : root.path("code").asText(null);
            if (res.statusCode() / 100 != 2 || !"OK".equals(code)) {
                throw new IamClientException("IAM " + method + " /" + path.replaceAll("\\?.*", "") + " failed: HTTP "
                        + res.statusCode() + " " + code, res.statusCode(), code, null);
            }
            return root.get("data");
        } catch (IOException e) {
            throw new IamClientException("IAM " + method + " /" + path.replaceAll("\\?.*", "") + " failed: " + e,
                    0, null, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IamClientException("Interrupted calling IAM", 0, null, e);
        }
    }

    private static <T> T convert(JsonNode node, Class<T> type) {
        try {
            return JSON.treeToValue(node, type);
        } catch (IOException e) {
            throw new IamClientException("Unexpected IAM response: " + e.getMessage(), 0, null, e);
        }
    }
}
