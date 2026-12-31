package com.basira.model.copilot;

import com.basira.model.domain.ModelErrors;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * 以<strong>提问人本人的令牌</strong>调用数据/知识服务（第 5 章）：检索、读取素材段落和图谱对象。
 * 数据服务按令牌中的组织做行级安全，问答只能看到本组织和公共的数据。
 */
public class UserDataClient {

    /** 数据服务返回 4xx：对象不存在、不可见或请求不被接受。 */
    public static final class Rejected extends RuntimeException {
        private final int status;
        private final String code;

        Rejected(int status, String code) {
            super("data service returned " + status + " " + code);
            this.status = status;
            this.code = code;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
        }
    }

    static final String SEMANTIC_UNAVAILABLE = "DATA-UNAVAIL-0003";

    private final URI base;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public UserDataClient(String baseUri, ObjectMapper json) {
        this.base = URI.create(baseUri.endsWith("/") ? baseUri : baseUri + "/");
        this.json = json;
    }

    public JsonNode get(String bearer, String path) {
        return send(bearer, "GET", path, null);
    }

    public JsonNode post(String bearer, String path, Object body) {
        return send(bearer, "POST", path, body);
    }

    /** 返回响应的 {@code data}。 */
    private JsonNode send(String bearer, String method, String path, Object body) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(15))
                    .header("Authorization", bearer).header("Accept", "application/json");
            if (traceId != null) {
                b.header("X-Trace-Id", traceId);
            }
            if (body != null) {
                b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            } else {
                b.method(method, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
            if (r.statusCode() / 100 != 2) {
                String code = null;
                try {
                    code = json.readTree(r.body()).path("code").asText(null);
                } catch (IOException ignored) {
                    // 非 JSON 响应
                }
                // 4xx：不存在、不可见、请求不被接受；语义检索未启用（DATA-UNAVAIL-0003）时由调用方改用关键词检索
                if (r.statusCode() / 100 == 4 || SEMANTIC_UNAVAILABLE.equals(code)) {
                    throw new Rejected(r.statusCode(), code);
                }
            }
            if (r.statusCode() / 100 != 2) {
                throw new BasiraException(ModelErrors.DEPENDENCY, Map.of("data", r.statusCode()));
            }
            return json.readTree(r.body()).path("data");
        } catch (IOException e) {
            throw new BasiraException(ModelErrors.DEPENDENCY, Map.of("data", "unreachable"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BasiraException(ModelErrors.DEPENDENCY, Map.of("data", "interrupted"));
        }
    }
}
