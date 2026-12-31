package com.basira.model.data;

import com.basira.model.domain.ModelErrors;
import com.basira.model.provider.ModelCallException;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.iamclient.IamClientException;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * 调用数据/知识服务（服务令牌，{@code X-Basira-Org-Id} 为作业所属组织）：素材元数据、下载地址、写入机器层。
 * 接口见《数据知识服务详细设计》5.2、10.3。
 */
public class DataClient {

    /** 数据服务返回 404：素材不存在或不可见，不再重试。 */
    public static class NotFound extends RuntimeException {
        public NotFound(String m) {
            super(m);
        }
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

    public Map<String, Object> asset(String orgId, String assetId) {
        return json.convertValue(call(orgId, "GET", "assets/" + assetId, null), new TypeReference<Map<String, Object>>() { });
    }

    /** 读取素材文件（内网对象存储，经 5 分钟有效的预签名地址；{@code url_scope=internal} 要内网地址）。 */
    public byte[] content(String orgId, String assetId, long maxBytes) {
        String url = call(orgId, "GET", "assets/" + assetId + "/download-url?url_scope=internal", null).path("url").asText();
        try {
            // 先看长度、再按上限读取（第 2 批实测第 21 项）：原来整个文件读进内存后才比较大小，
            // 超大文件会耗尽内存，使同一实例上的所有作业失败
            HttpResponse<java.io.InputStream> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofMinutes(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (java.io.InputStream in = r.body()) {
                if (r.statusCode() / 100 != 2) {
                    throw new BasiraException(ModelErrors.DEPENDENCY, Map.of("object_store", r.statusCode()));
                }
                long declared = r.headers().firstValueAsLong("Content-Length").orElse(-1);
                if (declared > maxBytes) {
                    throw new ModelCallException("TOO_LARGE", "content is " + declared + " bytes, limit " + maxBytes, false, false);
                }
                byte[] b = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxBytes + 1));
                if (b.length > maxBytes) {
                    throw new ModelCallException("TOO_LARGE", "content exceeds " + maxBytes + " bytes", false, false);
                }
                return b;
            }
        } catch (IOException e) {
            throw unavailable(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable(e);
        }
    }

    /** 当前的转写段（含说话人标签、起止时间）。 */
    public List<Map<String, Object>> segments(String orgId, String assetId) {
        return json.convertValue(call(orgId, "GET", "assets/" + assetId + "/segments", null),
                new TypeReference<List<Map<String, Object>>>() { });
    }

    /** 有效的人工修订转写；没有时为空。 */
    public java.util.Optional<Map<String, Object>> transcript(String orgId, String assetId) {
        try {
            return java.util.Optional.of(json.convertValue(call(orgId, "GET", "assets/" + assetId + "/transcript", null),
                    new TypeReference<Map<String, Object>>() { }));
        } catch (NotFound e) {
            return java.util.Optional.empty();
        }
    }

    /** 当前结果中的说话人（说话时长、段数、声音相似的候选）。 */
    public List<Map<String, Object>> speakers(String orgId, String assetId) {
        return json.convertValue(call(orgId, "GET", "assets/" + assetId + "/speakers", null),
                new TypeReference<List<Map<String, Object>>>() { });
    }

    /** 图谱实体（声纹登记时核对人物）。 */
    public Map<String, Object> entity(String orgId, String entityId) {
        return json.convertValue(call(orgId, "GET", "graph/entities/" + entityId, null), new TypeReference<Map<String, Object>>() { });
    }

    /** {@code PUT /assets/{id}/machine-results/{job_id}}：以作业 ID 为任务号，重复写入整体覆盖。 */
    public Map<String, Object> putMachineResults(String orgId, String assetId, String jobId, Map<String, Object> results) {
        return json.convertValue(call(orgId, "PUT", "assets/" + assetId + "/machine-results/" + jobId, results),
                new TypeReference<Map<String, Object>>() { });
    }

    private JsonNode call(String orgId, String method, String path, Object body) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        return tokens.call(token -> {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(60))
                        .header("Authorization", "Bearer " + token).header("X-Basira-Org-Id", orgId)
                        .header("Accept", "application/json");
                if (traceId != null) {
                    b.header("X-Trace-Id", traceId);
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
                if (r.statusCode() == 404) {
                    throw new NotFound(method + " " + path.replaceAll("/[A-Z]+-[0-9A-Z]+", "/{id}"));
                }
                if (r.statusCode() / 100 != 2) {
                    String code = json.readTree(r.body()).path("code").asText("");
                    throw new BasiraException(ModelErrors.DEPENDENCY, Map.of("status", r.statusCode(), "code", code));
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
        return new BasiraException(ModelErrors.DEPENDENCY, List.of(), Map.of("error", e.toString()), e);
    }
}
