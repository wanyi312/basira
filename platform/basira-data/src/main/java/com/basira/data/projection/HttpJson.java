package com.basira.data.projection;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

/**
 * 访问 Elasticsearch、Neo4j HTTP 接口的 JSON 客户端（JDK HttpClient，不引入各自的 Java 客户端）。
 * 凭据从文件读取（每次请求读取，轮换无需重启）：一行 {@code 用户名:密码} 用 Basic 认证，{@code ApiKey xxx} 原样作为认证头。
 */
public class HttpJson {

    /** 对方返回非 2xx。 */
    public static final class Failure extends RuntimeException {
        private final int status;

        public Failure(int status, String message) {
            super("HTTP " + status + ": " + message);
            this.status = status;
        }

        public int status() {
            return status;
        }
    }

    private final String base;
    private final String credentialsFile;
    private final Duration timeout;
    private final HttpClient http;
    private final ObjectMapper json;

    public HttpJson(String base, String credentialsFile, Duration timeout, ObjectMapper json) {
        this.base = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        this.credentialsFile = credentialsFile == null || credentialsFile.isBlank() ? null : credentialsFile;
        this.timeout = timeout;
        this.json = json;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public JsonNode send(String method, String path, Object body) {
        return send(method, path, body, "application/json");
    }

    /** @param contentType ES 的 _bulk 需要 {@code application/x-ndjson}；body 为字符串时原样发送 */
    public JsonNode send(String method, String path, Object body, String contentType) {
        try {
            String payload = body == null ? null : body instanceof String s ? s : json.writeValueAsString(body);
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path)).timeout(timeout)
                    .header("Accept", "application/json")
                    .method(method, payload == null ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));
            if (payload != null) {
                b.header("Content-Type", contentType);
            }
            String auth = authorization();
            if (auth != null) {
                b.header("Authorization", auth);
            }
            HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (r.statusCode() / 100 != 2) {
                String msg = r.body() == null ? "" : r.body();
                throw new Failure(r.statusCode(), msg.length() > 500 ? msg.substring(0, 500) : msg);
            }
            return r.body() == null || r.body().isBlank() ? json.nullNode() : json.readTree(r.body());
        } catch (IOException e) {
            throw new IllegalStateException("Request to " + base + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted", e);
        }
    }

    private String authorization() throws IOException {
        if (credentialsFile == null) {
            return null;
        }
        String line = Files.readString(Path.of(credentialsFile), StandardCharsets.UTF_8).strip();
        if (line.startsWith("ApiKey ") || line.startsWith("Bearer ")) {
            return line;
        }
        return "Basic " + Base64.getEncoder().encodeToString(line.getBytes(StandardCharsets.UTF_8));
    }

    public ObjectMapper json() {
        return json;
    }
}
