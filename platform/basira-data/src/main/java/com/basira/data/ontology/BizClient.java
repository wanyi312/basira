package com.basira.data.ontology;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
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
import java.util.Map;

/** 调用业务服务的内部接口（服务令牌）：本体。 */
public class BizClient {

    private final URI base;
    private final ServiceTokenProvider tokens;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();

    public BizClient(String baseUri, ServiceTokenProvider tokens, ObjectMapper json) {
        this.base = URI.create(baseUri.endsWith("/") ? baseUri : baseUri + "/");
        this.tokens = tokens;
        this.json = json;
    }

    /** {@code GET /internal/ontology/{version}} 或 {@code /internal/ontology/latest}。 */
    public Map<String, Object> ontology(Integer version) {
        return get("internal/ontology/" + (version == null ? "latest" : version), null);
    }

    /** 已签发报告的正文（在报告所属组织的上下文中调用）：{@code GET /internal/reports/{id}/text}。 */
    public Map<String, Object> reportText(String reportId) {
        return get("internal/reports/" + reportId + "/text", ContextHolder.require().orgId());
    }

    private Map<String, Object> get(String path, String orgId) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        return tokens.call(token -> {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + token).header("Accept", "application/json").GET();
                if (traceId != null) {
                    b.header("X-Trace-Id", traceId);
                }
                if (orgId != null) {
                    b.header("X-Basira-Org-Id", orgId);
                }
                HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() == 401) {
                    throw new IamClientException("unauthorized", 401, null, null);
                }
                if (r.statusCode() / 100 != 2) {
                    throw new IllegalStateException("Business service returned " + r.statusCode());
                }
                JsonNode data = json.readTree(r.body()).path("data");
                return json.convertValue(data, new TypeReference<Map<String, Object>>() { });
            } catch (IOException e) {
                throw new IllegalStateException(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
    }
}
