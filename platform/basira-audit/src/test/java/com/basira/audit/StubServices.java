package com.basira.audit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;

/** 模拟：账号权限服务（公钥、服务令牌、权限快照）、对象存储（/s3/桶/路径，PUT 保存、GET 读取）。 */
final class StubServices {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Map<String, List<String>> ROLE_PERMISSIONS = Map.of(
            "SEC_AUDITOR", List.of("audit.log:read-platform", "audit.log:export", "audit.alert:handle",
                    "audit.archive:manage"),
            "SEC_ADMIN", List.of("audit.log:read-auditor", "audit.alert:handle", "audit.alert-rule:manage"),
            "SYS_ADMIN", List.of(),
            "ORG_ADMIN", List.of("audit.log:read-org"),
            "MEMBER", List.of());

    final HttpServer server;
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    /** 对象锁定请求头（键 → 模式 + 到期时间）。 */
    final Map<String, String> locks = new ConcurrentHashMap<>();

    StubServices(RSAKey key) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            try {
                if (path.equals("/.well-known/jwks.json")) {
                    send(ex, 200, "application/json", jwks.getBytes(StandardCharsets.UTF_8));
                } else if (path.equals("/internal/service-token")) {
                    ok(ex, Map.of("token", "svc-token", "expires_at", "2099-01-01T00:00:00Z"));
                } else if (path.equals("/internal/permission-snapshot")) {
                    Map<String, Object> rp = new LinkedHashMap<>();
                    for (String org : List.of("ORG-A", "ORG-B")) {
                        for (String r : List.of("ORG_ADMIN", "MEMBER")) {
                            rp.put(org + ":" + r, ROLE_PERMISSIONS.get(r));
                        }
                    }
                    for (String r : List.of("SEC_AUDITOR", "SEC_ADMIN", "SYS_ADMIN")) {
                        rp.put("ROLE-" + r, ROLE_PERMISSIONS.get(r));
                    }
                    ok(ex, Map.of("version", 1, "role_permissions", rp));
                } else if (path.matches("/internal/accounts/[^/]+/authz")) {
                    ok(ex, Map.of("authz_version", 1, "status", "ACTIVE"));
                } else if (path.equals("/internal/permissions/register")) {
                    ok(ex, Map.of("snapshot_version", 1));
                } else if (path.startsWith("/s3/")) {
                    String k = path.substring("/s3/".length());
                    if ("PUT".equals(ex.getRequestMethod())) {
                        if (ex.getRequestHeaders().getFirst("Authorization") == null) {
                            send(ex, 403, "text/plain", new byte[0]);
                            return;
                        }
                        objects.put(k, ex.getRequestBody().readAllBytes());
                        String mode = ex.getRequestHeaders().getFirst("x-amz-object-lock-mode");
                        if (mode != null) {
                            locks.put(k, mode + " " + ex.getRequestHeaders().getFirst("x-amz-object-lock-retain-until-date"));
                        }
                        send(ex, 200, "text/plain", new byte[0]);
                    } else {
                        byte[] b = objects.get(k);
                        send(ex, b == null ? 404 : 200, "application/octet-stream", b == null ? new byte[0] : b);
                    }
                } else {
                    send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                send(ex, 500, "text/plain", e.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
    }

    String uri() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private static void ok(HttpExchange ex, Object data) throws IOException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", "OK");
        body.put("data", data);
        send(ex, 200, "application/json", JSON.writeValueAsBytes(body));
    }

    private static void send(HttpExchange ex, int status, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            ex.getResponseBody().write(body);
        }
        ex.close();
    }
}
