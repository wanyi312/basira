package com.basira.biz.client;

import com.basira.biz.domain.BizErrors;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/** 通知交付服务：提供跨组织报告快照前反查授权（{@code GET /internal/grants/{id}?report_id=}）。 */
public class NtfClient {

    private final URI base;
    private final ServiceTokenProvider tokens;
    private final ObjectMapper json;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    public NtfClient(String baseUri, ServiceTokenProvider tokens, ObjectMapper json) {
        this.base = URI.create(baseUri.endsWith("/") ? baseUri : baseUri + "/");
        this.tokens = tokens;
        this.json = json;
    }

    public boolean grantValid(String reportOrgId, String grantId, String reportId) {
        return tokens.call(token -> {
            try {
                HttpRequest r = HttpRequest.newBuilder(base.resolve("internal/grants/" + DataClient.enc(grantId) + "?report_id="
                                + DataClient.enc(reportId))).timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer " + token).header("X-Basira-Org-Id", reportOrgId).GET().build();
                HttpResponse<byte[]> resp = http.send(r, HttpResponse.BodyHandlers.ofByteArray());
                if (resp.statusCode() == 404) {
                    return false;
                }
                if (resp.statusCode() / 100 != 2) {
                    throw new BasiraException(BizErrors.DEPENDENCY, Map.of("service", "ntf", "status", resp.statusCode()));
                }
                return json.readTree(resp.body()).path("data").path("valid").asBoolean(false);
            } catch (IOException e) {
                throw new BasiraException(BizErrors.DEPENDENCY, List.of(), Map.of("service", "ntf"), e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new BasiraException(BizErrors.DEPENDENCY, List.of(), Map.of("service", "ntf"), e);
            }
        });
    }
}
