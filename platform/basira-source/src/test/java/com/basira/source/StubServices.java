package com.basira.source;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 模拟：账号权限服务（服务令牌、权限快照、公钥）、数据/知识服务（素材登记、完成、拒收、下载地址）、对象存储（预签名地址）、
 * 外部信源（新闻订阅、ADS-B 接口，路径 /ext/**）。
 */
final class StubServices {

    record Feed(int status, Map<String, String> headers, byte[] body) {
        static Feed ok(String contentType, String body) {
            return new Feed(200, Map.of("Content-Type", contentType), body.getBytes(StandardCharsets.UTF_8));
        }
    }

    record Request(String path, Map<String, String> headers, String query, String method, String body) {
    }

    record Asset(String id, String orgId, JsonNode body) {
    }

    static final Map<String, List<String>> ROLE_PERMISSIONS = Map.of(
            "ORG_ADMIN", List.of(),
            "REVIEWER", List.of("source.asset:upload", "source.search:execute", "source.search:review"),
            "MEMBER", List.of("source.asset:upload", "source.search:execute"),
            "SYS_ADMIN", List.of("source.config:manage"));

    static final ObjectMapper JSON = new ObjectMapper();

    final HttpServer server;
    final Map<String, java.util.function.Function<Request, Feed>> ext = new ConcurrentHashMap<>();
    final List<Request> extRequests = new CopyOnWriteArrayList<>();
    final Map<String, Asset> assets = new ConcurrentHashMap<>();
    /** 地理栅格写入：路径|组织 → 请求体 */
    final Map<String, JsonNode> geoLayers = new ConcurrentHashMap<>();
    final Map<String, JsonNode> completed = new ConcurrentHashMap<>();
    /** 非空时，下一次 complete 按“与该素材内容相同”返回 DUPLICATE。 */
    volatile String duplicateOfNext;
    final Map<String, String> rejected = new ConcurrentHashMap<>();
    final Map<String, byte[]> blobs = new ConcurrentHashMap<>();
    final AtomicInteger seq = new AtomicInteger();
    volatile boolean dataDown;

    StubServices(RSAKey key) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            byte[] body = ex.getRequestBody().readAllBytes();
            try {
                if (path.startsWith("/ext/")) {
                    Request req = new Request(path, headers(ex), ex.getRequestURI().getRawQuery(), method,
                            new String(body, StandardCharsets.UTF_8));
                    extRequests.add(req);
                    var f = ext.get(path);
                    Feed feed = f == null ? new Feed(404, Map.of(), new byte[0]) : f.apply(req);
                    feed.headers().forEach((k, v) -> ex.getResponseHeaders().set(k, v));
                    ex.sendResponseHeaders(feed.status(), feed.body().length == 0 ? -1 : feed.body().length);
                    if (feed.body().length > 0) {
                        ex.getResponseBody().write(feed.body());
                    }
                    ex.close();
                } else if (path.equals("/.well-known/jwks.json")) {
                    send(ex, 200, "application/json", jwks.getBytes(StandardCharsets.UTF_8));
                } else if (path.equals("/internal/service-token")) {
                    ok(ex, Map.of("token", "svc-token", "expires_at", "2099-01-01T00:00:00Z"));
                } else if (path.equals("/internal/permission-snapshot")) {
                    Map<String, Object> rp = new LinkedHashMap<>();
                    for (String org : List.of("ORG-A", "ORG-B")) {
                        for (String r : List.of("ORG_ADMIN", "REVIEWER", "MEMBER")) {
                            rp.put(org + ":" + r, ROLE_PERMISSIONS.get(r));
                        }
                    }
                    rp.put("ROLE-SYS_ADMIN", ROLE_PERMISSIONS.get("SYS_ADMIN"));
                    ok(ex, Map.of("version", 1, "role_permissions", rp));
                } else if (path.matches("/internal/accounts/[^/]+/authz")) {
                    ok(ex, Map.of("authz_version", 1, "status", "ACTIVE"));
                } else if (path.equals("/internal/permissions/register")) {
                    ok(ex, Map.of("snapshot_version", 1));
                } else if (path.startsWith("/assets")) {
                    data(ex, method, path, body);
                } else if (path.startsWith("/geo-layers/") && method.equals("PUT")) {
                    if (dataDown || !"Bearer svc-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
                        send(ex, dataDown ? 503 : 401, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        geoLayers.put(path + "|" + ex.getRequestHeaders().getFirst("X-Basira-Org-Id"), JSON.readTree(body));
                        ok(ex, Map.of("cells", JSON.readTree(body).path("cells").size()));
                    }
                } else if (path.startsWith("/blob/")) {
                    blob(ex, method, path.substring("/blob/".length()), body);
                } else {
                    send(ex, 404, "application/json", "{\"code\":\"NOT_FOUND\"}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                send(ex, 500, "text/plain", e.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
    }

    private void data(HttpExchange ex, String method, String path, byte[] body) throws IOException {
        String org = ex.getRequestHeaders().getFirst("X-Basira-Org-Id");
        if (dataDown) {
            send(ex, 503, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (org == null || !"Bearer svc-token".equals(ex.getRequestHeaders().getFirst("Authorization"))) {
            send(ex, 401, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (method.equals("POST") && path.equals("/assets")) {
            JsonNode b = JSON.readTree(body);
            String hash = b.path("content_hash").asText(null);
            if (hash != null) {
                for (Asset a : assets.values()) {
                    if (a.orgId().equals(org) && hash.equals(a.body().path("content_hash").asText(null))) {
                        ok(ex, Map.of("id", a.id(), "existing", true));
                        return;
                    }
                }
            }
            String id = "AST-" + seq.incrementAndGet();
            assets.put(id, new Asset(id, org, b));
            ok(ex, Map.of("id", id, "upload_url", blobBase(ex) + "/blob/" + id, "upload_expires_at", "2099-01-01T00:00:00Z",
                    "existing", false));
            return;
        }
        String[] parts = path.split("/");
        Asset a = parts.length > 2 ? assets.get(parts[2]) : null;
        if (a == null || !a.orgId().equals(org)) {
            send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (method.equals("POST") && path.endsWith("/complete")) {
            completed.put(a.id(), JSON.readTree(body));
            String dup = duplicateOfNext;
            duplicateOfNext = null;
            ok(ex, dup == null ? Map.of("status", "STORED") : Map.of("status", "DUPLICATE", "duplicate_of", dup));
        } else if (method.equals("POST") && path.endsWith("/reject")) {
            rejected.put(a.id(), JSON.readTree(body).path("reason").asText());
            blobs.remove(a.id());
            ok(ex, Map.of());
        } else if (method.equals("GET") && path.endsWith("/download-url")) {
            ok(ex, Map.of("url", blobBase(ex) + "/blob/" + a.id()));
        } else {
            send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
        }
    }

    private void blob(HttpExchange ex, String method, String id, byte[] body) throws IOException {
        if (method.equals("PUT")) {
            blobs.put(id, body);
            send(ex, 200, "text/plain", new byte[0]);
            return;
        }
        byte[] b = blobs.get(id);
        if (b == null) {
            send(ex, 404, "text/plain", new byte[0]);
            return;
        }
        String range = ex.getRequestHeaders().getFirst("Range");
        if (range != null && range.startsWith("bytes=0-")) {
            int end = Math.min(b.length - 1, Integer.parseInt(range.substring("bytes=0-".length())));
            ex.getResponseHeaders().set("Content-Range", "bytes 0-" + end + "/" + b.length);
            send(ex, 206, "application/octet-stream", java.util.Arrays.copyOf(b, end + 1));
        } else {
            send(ex, 200, "application/octet-stream", b);
        }
    }

    /**
     * 与数据服务相同：要了 {@code url_scope=internal} 才给内网地址（本模拟服务），否则给对外地址。
     * 对外地址在测试中访问不到，服务自己上传、下载时忘了要内网地址会直接失败。
     */
    String blobBase(HttpExchange ex) {
        String q = ex.getRequestURI().getRawQuery();
        return q != null && q.contains("url_scope=internal") ? uri() : "http://public.invalid";
    }

    String uri() {
        return "http://localhost:" + server.getAddress().getPort();
    }

    List<Asset> assetsOf(String sourceId) {
        List<Asset> out = new ArrayList<>();
        for (Asset a : assets.values()) {
            if (sourceId.equals(a.body().path("source_id").asText(null))) {
                out.add(a);
            }
        }
        out.sort(java.util.Comparator.comparing(a -> Integer.parseInt(a.id().substring(4))));
        return out;
    }

    static Map<String, String> headers(HttpExchange ex) {
        Map<String, String> h = new LinkedHashMap<>();
        ex.getRequestHeaders().forEach((k, v) -> h.put(k.toLowerCase(java.util.Locale.ROOT), v.get(0)));
        return h;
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
