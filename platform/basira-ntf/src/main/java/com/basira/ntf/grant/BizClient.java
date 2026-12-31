package com.basira.ntf.grant;

import com.basira.ntf.domain.NtfErrors;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 调用业务服务的内部接口（只接受本服务的服务令牌）。请求头 {@code X-Basira-Org-Id} 为报告所属组织，
 * 业务服务在该组织的上下文中读取快照，并反查本服务确认授权有效。
 */
public class BizClient {

    private static final Logger log = LoggerFactory.getLogger(BizClient.class);

    private final URI base;
    private final ServiceTokenProvider tokens;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public BizClient(String baseUri, ServiceTokenProvider tokens, ObjectMapper json) {
        this.base = URI.create(baseUri.endsWith("/") ? baseUri : baseUri + "/");
        this.tokens = tokens;
        this.json = json;
    }

    /** {@code GET /internal/reports/{id}/snapshot?grant_id=}：快照正文（JSON）。 */
    public JsonNode snapshot(String reportOrgId, String reportId, String grantId) {
        byte[] body = get(reportOrgId, "internal/reports/" + enc(reportId) + "/snapshot?grant_id=" + enc(grantId),
                "application/json");
        try {
            JsonNode root = json.readTree(body);
            return root.path("data");
        } catch (IOException e) {
            throw unavailable(e);
        }
    }

    /** {@code GET /internal/reports/{id}/snapshot.pdf?grant_id=}：快照 PDF。 */
    public byte[] snapshotPdf(String reportOrgId, String reportId, String grantId) {
        return get(reportOrgId, "internal/reports/" + enc(reportId) + "/snapshot.pdf?grant_id=" + enc(grantId),
                "application/pdf");
    }

    /** {@code GET /internal/approvals/open-tasks?org_id=}：该组织所有未完成的审批任务（对账用）。 */
    public JsonNode openTasks(String orgId) {
        byte[] body = get(orgId, "internal/approvals/open-tasks?org_id=" + enc(orgId), "application/json");
        try {
            return json.readTree(body).path("data");
        } catch (IOException e) {
            throw unavailable(e);
        }
    }

    private byte[] get(String orgId, String path, String accept) {
        String traceId = ContextHolder.current().map(BasiraContext::traceId).orElse(null);
        return tokens.call(token -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(20))
                    .header("Authorization", "Bearer " + token)
                    .header("X-Basira-Org-Id", orgId)
                    .header("Accept", accept).GET();
            if (traceId != null) {
                b.header("X-Trace-Id", traceId);
            }
            try {
                HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
                if (r.statusCode() == 401) {
                    throw new com.basira.sdk.iamclient.IamClientException("unauthorized", 401, null, null);
                }
                if (r.statusCode() / 100 != 2) {
                    log.warn("Business service {} returned {}", path.replaceAll("\\?.*", ""), r.statusCode());
                    throw new BasiraException(NtfErrors.BIZ_UNAVAILABLE, Map.of("status", r.statusCode()));
                }
                return r.body();
            } catch (IOException e) {
                throw unavailable(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw unavailable(e);
            }
        });
    }

    private static BasiraException unavailable(Exception e) {
        return new BasiraException(NtfErrors.BIZ_UNAVAILABLE, java.util.List.of(), Map.of("error", e.toString()), e);
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
