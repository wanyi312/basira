package com.basira.data.search;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.iamclient.IamClientException;
import com.basira.sdk.iamclient.ServiceTokenProvider;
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
 * 调用模型引擎服务的同步接口（服务令牌，{@code X-Basira-Org-Id} 为当前组织，配额按组织计）。
 * 部署时 basira-data 的服务客户端需要 {@code me.model:invoke} 权限。
 */
public class ModelClient {

    private final URI base;
    private final ServiceTokenProvider tokens;
    private final ObjectMapper json;
    private final Duration timeout;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public ModelClient(String baseUri, ServiceTokenProvider tokens, ObjectMapper json, Duration timeout) {
        this.base = URI.create(baseUri.endsWith("/") ? baseUri : baseUri + "/");
        this.tokens = tokens;
        this.json = json;
        this.timeout = timeout;
    }

    /** {@code POST /v1/embed}：检索查询的向量（按查询套用向量模型的输入模板）。 */
    public float[] embed(String text) {
        JsonNode v = post("v1/embed", Map.of("texts", List.of(text), "input_type", "query")).path("vectors").path(0);
        if (!v.isArray() || v.isEmpty()) {
            throw new IllegalStateException("Model engine returned no vector");
        }
        float[] out = new float[v.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (float) v.get(i).asDouble();
        }
        return out;
    }

    /** 返回响应的 {@code data}。 */
    public JsonNode post(String path, Object body) {
        BasiraContext ctx = ContextHolder.require();
        return tokens.call(token -> {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(timeout)
                        .header("Authorization", "Bearer " + token).header("X-Basira-Org-Id", ctx.orgId())
                        .header("Content-Type", "application/json").header("Accept", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
                if (ctx.traceId() != null) {
                    b.header("X-Trace-Id", ctx.traceId());
                }
                HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() == 401) {
                    throw new IamClientException("unauthorized", 401, null, null);
                }
                if (r.statusCode() / 100 != 2) {
                    throw new ModelUnavailable(r.statusCode());
                }
                return json.readTree(r.body()).path("data");
            } catch (IOException e) {
                throw new ModelUnavailable(0);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
    }

    /** 模型引擎不可用或拒绝（配额用尽、无可用模型）。 */
    public static final class ModelUnavailable extends RuntimeException {
        private final int status;

        public ModelUnavailable(int status) {
            super("Model engine unavailable (" + status + ")");
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
