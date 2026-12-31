package com.basira.data;

import com.basira.data.blob.SigV4;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 模拟：账号权限服务（公钥、服务令牌、权限快照）、业务服务（本体）、对象存储（S3 协议，校验签名）。
 */
final class StubServices {

    static final String ACCESS = "test-access";
    static final String SECRET = "test-secret-key";
    static final String READ = "data.content:read";
    static final Map<String, List<String>> ROLE_PERMISSIONS = Map.of(
            "ORG_ADMIN", List.of(READ, "data.kb:manage"),
            "REVIEWER", List.of(READ),
            "MEMBER", List.of(READ),
            "PUBLIC_CURATOR", List.of(READ));

    static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter AMZ = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    final HttpServer server;
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final AtomicInteger badSignatures = new AtomicInteger();
    final SigV4 signer = new SigV4(ACCESS, SECRET, "us-east-1");
    volatile Map<String, Object> ontology;
    /** 已签发报告的正文（/internal/reports/{id}/text），以及调用时带的组织头。 */
    final Map<String, Map<String, Object>> reports = new ConcurrentHashMap<>();
    final Map<String, String> reportOrgHeader = new ConcurrentHashMap<>();
    final AtomicInteger embedCalls = new AtomicInteger();
    volatile boolean modelDown;
    volatile boolean bizDown;
    final AtomicInteger ontologyFetches = new AtomicInteger();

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
                    for (String org : List.of("ORG-A", "ORG-B", "ORG-C")) {
                        for (String r : List.of("ORG_ADMIN", "REVIEWER", "MEMBER")) {
                            rp.put(org + ":" + r, ROLE_PERMISSIONS.get(r));
                        }
                    }
                    rp.put("PUBLIC:PUBLIC_CURATOR", ROLE_PERMISSIONS.get("PUBLIC_CURATOR"));
                    ok(ex, Map.of("version", 1, "role_permissions", rp));
                } else if (path.matches("/internal/accounts/[^/]+/authz")) {
                    ok(ex, Map.of("authz_version", 1, "status", "ACTIVE"));
                } else if (path.equals("/internal/permissions/register")) {
                    ok(ex, Map.of("snapshot_version", 1));
                } else if (path.matches("/internal/reports/[^/]+/text")) {
                    String id = path.split("/")[3];
                    reportOrgHeader.put(id, String.valueOf(ex.getRequestHeaders().getFirst("X-Basira-Org-Id")));
                    Map<String, Object> r = reports.get(id);
                    if (r == null) {
                        send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        ok(ex, r);
                    }
                } else if (path.equals("/v1/embed")) {
                    embedCalls.incrementAndGet();
                    ex.getRequestBody().readAllBytes();
                    if (modelDown) {
                        send(ex, 503, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    ok(ex, Map.of("model", "stub-embed", "vectors", List.of(List.of(0.1, 0.2, 0.3, 0.4))));
                } else if (path.startsWith("/internal/ontology/")) {
                    ontologyFetches.incrementAndGet();
                    if (bizDown || ontology == null) {
                        send(ex, 503, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        ok(ex, ontology);
                    }
                } else if (path.startsWith("/basira-raw/")) {
                    s3(ex, path.substring("/basira-raw/".length()));
                } else {
                    send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                send(ex, 500, "text/plain", e.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
    }

    /** 对象存储：预签名地址或 Authorization 头，签名不对返回 403（与 MinIO 相同）。 */
    private void s3(HttpExchange ex, String key) throws IOException {
        String method = ex.getRequestMethod();
        byte[] body = ex.getRequestBody().readAllBytes();
        URI url;
        try {
            url = new URI("http", ex.getRequestHeaders().getFirst("Host"), ex.getRequestURI().getPath(), null, null);
        } catch (Exception e) {
            throw new IOException(e);
        }
        if (!verify(ex, method, url)) {
            badSignatures.incrementAndGet();
            send(ex, 403, "application/xml", "<Error><Code>SignatureDoesNotMatch</Code></Error>".getBytes(StandardCharsets.UTF_8));
            return;
        }
        switch (method) {
            case "PUT" -> {
                objects.put(key, body);
                send(ex, 200, "text/plain", new byte[0]);
            }
            case "DELETE" -> {
                objects.remove(key);
                send(ex, 204, "text/plain", new byte[0]);
            }
            case "HEAD" -> {
                byte[] b = objects.get(key);
                if (b == null) {
                    ex.sendResponseHeaders(404, -1);
                } else {
                    ex.getResponseHeaders().set("Content-Length", String.valueOf(b.length));
                    ex.sendResponseHeaders(200, -1);
                }
                ex.close();
            }
            default -> {
                byte[] b = objects.get(key);
                if (b == null) {
                    send(ex, 404, "text/plain", new byte[0]);
                } else {
                    send(ex, 200, "application/octet-stream", b);
                }
            }
        }
    }

    private boolean verify(HttpExchange ex, String method, URI url) {
        String query = ex.getRequestURI().getRawQuery();
        if (query != null && query.contains("X-Amz-Signature=")) {
            Map<String, String> q = new LinkedHashMap<>();
            for (String p : query.split("&")) {
                int i = p.indexOf('=');
                q.put(p.substring(0, i), java.net.URLDecoder.decode(p.substring(i + 1), StandardCharsets.UTF_8));
            }
            Instant at = AMZ.parse(q.get("X-Amz-Date"), Instant::from);
            Duration ttl = Duration.ofSeconds(Long.parseLong(q.get("X-Amz-Expires")));
            String expected = signer.presign(method, url, at, ttl).getRawQuery();
            return expected.equals(query);
        }
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        String date = ex.getRequestHeaders().getFirst("x-amz-date");
        if (auth == null || date == null) {
            return false;
        }
        Instant at = AMZ.parse(date, Instant::from);
        return auth.equals(signer.headers(method, url, at).get("Authorization"));
    }

    String uri() {
        return "http://localhost:" + server.getAddress().getPort();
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
