package com.basira.source.data;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.iamclient.IamClientException;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.basira.source.domain.SourceErrors;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 调用数据/知识服务的原始层接口（服务令牌，请求头 {@code X-Basira-Org-Id} 为素材所属组织），以及对象存储的预签名地址。
 * 接口约定见《信源服务详细设计》12.3（数据/知识服务按此实现）。
 */
public class DataClient {

    private static final Logger log = LoggerFactory.getLogger(DataClient.class);

    /** 登记结果。{@code existing} 为 true 时内容已存在（同组织同指纹），不需要上传。 */
    public record AssetTicket(String id, String uploadUrl, Instant uploadExpiresAt, boolean existing) {
    }

    /** 对象存储中的文件：总大小和开头的字节。 */
    public record Head(long totalBytes, byte[] bytes) {
    }

    private final URI base;
    private final ServiceTokenProvider tokens;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public DataClient(String baseUri, ServiceTokenProvider tokens, ObjectMapper json) {
        this.base = URI.create(baseUri.endsWith("/") ? baseUri : baseUri + "/");
        this.tokens = tokens;
        this.json = json;
    }

    /**
     * {@code POST /assets}：登记素材，返回预签名上传地址；同组织同 content_hash 时返回已有素材。
     * {@code forSelf}：本服务自己上传（内网地址，{@code url_scope=internal}）；否则地址转交给浏览器（对外地址）。
     */
    public AssetTicket register(String orgId, Map<String, Object> asset, boolean forSelf) {
        JsonNode d = call(orgId, "POST", forSelf ? "assets?url_scope=internal" : "assets", asset);
        return new AssetTicket(d.path("id").asText(), d.path("upload_url").asText(null),
                d.hasNonNull("upload_expires_at") ? Instant.parse(d.path("upload_expires_at").asText()) : null,
                d.path("existing").asBoolean(false));
    }

    /**
     * {@code POST /assets/{id}/complete}：文件已上传并通过校验，素材进入 STORED，数据服务发出 data.asset.stored。
     * 与本组织已有素材内容相同时素材为 DUPLICATE（原素材取两者中较高的密级），返回原素材 ID；否则返回 null。
     */
    public String complete(String orgId, String assetId, Map<String, Object> facts) {
        JsonNode d = call(orgId, "POST", "assets/" + assetId + "/complete", facts);
        return d != null && "DUPLICATE".equals(d.path("status").asText()) ? d.path("duplicate_of").asText(null) : null;
    }

    /** {@code POST /assets/{id}/reject}：上传校验失败，素材标记 REJECTED，数据服务删除文件。 */
    public void reject(String orgId, String assetId, String reason) {
        call(orgId, "POST", "assets/" + assetId + "/reject", Map.of("reason", reason));
    }

    /** {@code GET /assets/{id}/download-url}：5 分钟有效的预签名下载地址（本服务自己读，内网地址）。 */
    public URI downloadUrl(String orgId, String assetId) {
        return URI.create(call(orgId, "GET", "assets/" + assetId + "/download-url?url_scope=internal", null).path("url").asText());
    }

    /** 上传到预签名地址（内网对象存储，不经出口代理）。 */
    public void put(String url, byte[] body, String contentType) {
        try {
            HttpResponse<Void> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                    .header("Content-Type", contentType).PUT(HttpRequest.BodyPublishers.ofByteArray(body)).build(),
                    HttpResponse.BodyHandlers.discarding());
            if (r.statusCode() / 100 != 2) {
                throw new BasiraException(SourceErrors.DATA_UNAVAILABLE, Map.of("object_store", r.statusCode()));
            }
        } catch (IOException e) {
            throw unavailable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable(e);
        }
    }

    /** 读取文件开头 {@code n} 个字节和总大小（Range 请求）。文件不存在时返回 null。 */
    public Head head(URI url, int n) {
        try {
            HttpResponse<byte[]> r = http.send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(30))
                    .header("Range", "bytes=0-" + (n - 1)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() == 404) {
                return null;
            }
            if (r.statusCode() == 416) {
                return new Head(0, new byte[0]); // 空文件
            }
            if (r.statusCode() / 100 != 2) {
                throw new BasiraException(SourceErrors.DATA_UNAVAILABLE, Map.of("object_store", r.statusCode()));
            }
            long total = r.body().length;
            String range = r.headers().firstValue("Content-Range").orElse(null);
            if (r.statusCode() == 206 && range != null && range.contains("/")) {
                String t = range.substring(range.indexOf('/') + 1).trim();
                if (!t.equals("*")) {
                    total = Long.parseLong(t);
                }
            } else if (r.statusCode() == 200) {
                total = r.headers().firstValueAsLong("Content-Length").orElse(total);
            }
            byte[] b = r.body().length > n ? java.util.Arrays.copyOf(r.body(), n) : r.body();
            return new Head(total, b);
        } catch (IOException e) {
            throw unavailable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable(e);
        }
    }

    /** 以流的方式读取整个文件（病毒扫描）。 */
    public InputStream open(URI url) throws IOException {
        try {
            HttpResponse<InputStream> r = http.send(HttpRequest.newBuilder(url).timeout(Duration.ofMinutes(30)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            if (r.statusCode() / 100 != 2) {
                r.body().close();
                throw new IOException("Object store returned " + r.statusCode());
            }
            return r.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    /** 地理栅格图层：替换一天的数据（批量导入，如 gpsjam）。 */
    public JsonNode putGeoLayer(String orgId, String layer, java.time.LocalDate day, String sourceId, List<Map<String, Object>> cells) {
        return call(orgId, "PUT", "geo-layers/" + layer + "/days/" + day, Map.of("source_id", sourceId, "cells", cells),
                Duration.ofSeconds(120));
    }

    private JsonNode call(String orgId, String method, String path, Object body) {
        return call(orgId, method, path, body, Duration.ofSeconds(20));
    }

    private JsonNode call(String orgId, String method, String path, Object body, Duration timeout) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        // 写请求带幂等键：令牌过期重试时沿用同一个键，数据服务不会重复登记
        String idempotencyKey = "GET".equals(method) ? null : java.util.UUID.randomUUID().toString();
        return tokens.call(token -> {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout)
                        .header("Authorization", "Bearer " + token)
                        .header("X-Basira-Org-Id", orgId)
                        .header("Accept", "application/json");
                if (traceId != null) {
                    b.header("X-Trace-Id", traceId);
                }
                if (idempotencyKey != null) {
                    b.header("Idempotency-Key", idempotencyKey);
                }
                if (body != null) {
                    b.header("Content-Type", "application/json")
                            .method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
                } else {
                    b.method(method, HttpRequest.BodyPublishers.noBody());
                }
                HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() == 401) {
                    throw new IamClientException("unauthorized", 401, null, null);
                }
                if (r.statusCode() / 100 != 2) {
                    log.warn("Data service {} {} returned {}", method, path.replaceAll("/[A-Z]+-[0-9A-Z]+", "/{id}"), r.statusCode());
                    throw new BasiraException(SourceErrors.DATA_UNAVAILABLE, Map.of("status", r.statusCode()));
                }
                return json.readTree(r.body()).path("data");
            } catch (IOException e) {
                throw unavailable(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw unavailable(e);
            }
        });
    }

    private static BasiraException unavailable(Exception e) {
        return new BasiraException(SourceErrors.DATA_UNAVAILABLE, List.of(), Map.of("error", e.toString()), e);
    }
}
