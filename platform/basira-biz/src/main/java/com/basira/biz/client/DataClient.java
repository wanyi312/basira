package com.basira.biz.client;

import com.basira.biz.domain.BizErrors;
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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 以本服务身份调用数据/知识服务（服务令牌，{@code X-Basira-Org-Id} 为当前上下文的组织）。
 * 写接口带 {@code Idempotency-Key}（由调用方给出确定的键，重试时不重复执行）。接口见《数据知识服务详细设计》10.3。
 * 工作台的读请求不经此类，而是以用户本人的令牌转发（{@link UserForwarder}）。
 */
public class DataClient {

    /** 数据服务返回 4xx（不重试）：带数据服务的错误码。 */
    public static class Rejected extends RuntimeException {
        private final int status;
        private final String code;
        private final String detail;

        public Rejected(int status, String code) {
            this(status, code, null);
        }

        /** {@code detail}：数据服务返回的说明（如版本冲突时改了哪些字段），用于告诉审批人为什么没有执行。 */
        public Rejected(int status, String code, String detail) {
            super("data service rejected: " + status + " " + code);
            this.status = status;
            this.code = code;
            this.detail = detail;
        }

        public String detail() {
            return detail;
        }

        public int status() {
            return status;
        }

        public String code() {
            return code;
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

    public Map<String, Object> asset(String assetId) {
        return map(call("GET", "assets/" + enc(assetId), null, null));
    }

    /** 同一事件的其他报道和报道它的平台数（跨平台同发现，doc/跨平台同发现设计.md）。 */
    public Map<String, Object> sameEvent(String assetId) {
        return map(call("GET", "assets/" + enc(assetId) + "/same-event", null, null));
    }

    public List<Map<String, Object>> mentions(String assetId) {
        return list(call("GET", "assets/" + enc(assetId) + "/mentions", null, null));
    }

    public List<Map<String, Object>> assertions(String assetId) {
        return list(call("GET", "assets/" + enc(assetId) + "/assertions", null, null));
    }

    public List<Map<String, Object>> segments(String assetId) {
        return list(call("GET", "assets/" + enc(assetId) + "/segments", null, null));
    }

    /** 消歧候选：本组织和公共图谱中匹配键相交的实体，识别码命中的排在前面。 */
    public List<Map<String, Object>> resolve(List<String> keys, List<String> names, String type) {
        return resolve(keys, names, type, false);
    }

    /** includeDenied：也返回已否决的实体（state=denied），用于否决记忆。 */
    public List<Map<String, Object>> resolve(List<String> keys, List<String> names, String type, boolean includeDenied) {
        StringBuilder q = new StringBuilder("graph/resolve?");
        q.append(keys.stream().map(k -> "keys=" + enc(k)).collect(Collectors.joining("&")));
        for (String n : names) {
            q.append("&names=").append(enc(n));
        }
        if (type != null) {
            q.append("&type=").append(enc(type));
        }
        if (includeDenied) {
            q.append("&include_denied=true");
        }
        return list(call("GET", q.toString(), null, null));
    }

    public Map<String, Object> entity(String id) {
        return map(call("GET", "graph/entities/" + enc(id), null, null));
    }

    /** 可能与该实体是同一目标的实体（doc/实体手工合并设计.md 第 10 节）。 */
    public List<Map<String, Object>> similar(String id, Map<String, Object> body) {
        return list(call("POST", "graph/entities/" + enc(id) + "/similar", body, null));
    }

    public Map<String, Object> relation(String id) {
        return map(call("GET", "graph/relations/" + enc(id), null, null));
    }

    public Map<String, Object> lineage(String type, String id) {
        return map(call("GET", "lineage/" + enc(type) + "/" + enc(id), null, null));
    }

    /** 实体的属性值（按来源）；includeRetracted 时含已撤回的值。 */
    public List<Map<String, Object>> propertyValues(String entityId, boolean includeRetracted) {
        return list(call("GET", "graph/entities/" + enc(entityId) + "/property-values" + (includeRetracted ? "?include_retracted=true" : ""),
                null, null));
    }

    /** 实体列表（数据服务 {@code GET /graph/entities}，q 模糊匹配）。 */
    public Map<String, Object> entities(String q, String type, String org, int offset, int limit) {
        StringBuilder u = new StringBuilder("graph/entities?offset=").append(offset).append("&limit=").append(limit);
        if (q != null && !q.isBlank()) {
            u.append("&q=").append(enc(q));
        }
        if (type != null && !type.isBlank()) {
            u.append("&type=").append(enc(type));
        }
        if (org != null) {
            u.append("&org=").append(enc(org));
        }
        return map(call("GET", u.toString(), null, null));
    }

    public Map<String, Object> subgraph(Map<String, Object> body) {
        return map(call("POST", "graph/subgraph", body, null));
    }

    public Map<String, Object> changes(Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "graph/changes", body, idempotencyKey));
    }

    /** 人工修订音频转写（数据服务 {@code POST /assets/{id}/transcript}）。 */
    public Map<String, Object> editTranscript(String assetId, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "assets/" + enc(assetId) + "/transcript", body, idempotencyKey));
    }

    /** 纠正素材密级、语种（数据服务 {@code POST /assets/{id}/correct}）。 */
    public Map<String, Object> correctAsset(String assetId, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "assets/" + enc(assetId) + "/correct", body, idempotencyKey));
    }

    /** 获取记录与纠正记录。 */
    public Map<String, Object> assetProvenance(String assetId) {
        return map(call("GET", "assets/" + enc(assetId) + "/acquisitions", null, null));
    }

    public Map<String, Object> archiveAsset(String assetId, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "assets/" + enc(assetId) + "/archive", body, idempotencyKey));
    }

    public Map<String, Object> restoreAsset(String assetId, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "assets/" + enc(assetId) + "/restore", body, idempotencyKey));
    }

    public Map<String, Object> confirmSpeaker(String assetId, String label, Map<String, Object> body, String idempotencyKey) {
        return map(call("PUT", "assets/" + enc(assetId) + "/speakers/" + enc(label) + "/identity", body, idempotencyKey));
    }

    public Map<String, Object> revokeSpeaker(String assetId, String label, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "assets/" + enc(assetId) + "/speakers/" + enc(label) + "/identity:revoke", body, idempotencyKey));
    }

    public Map<String, Object> promote(Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "graph/promote", body, idempotencyKey));
    }

    /** 可信降级（评审 Z31）。 */
    public Map<String, Object> demote(Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "graph/demote", body, idempotencyKey));
    }

    public Map<String, Object> merge(String keepId, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "graph/entities/" + enc(keepId) + "/merge", body, idempotencyKey));
    }

    public Map<String, Object> split(String keepId, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "graph/entities/" + enc(keepId) + "/split", body, idempotencyKey));
    }

    public List<Map<String, Object>> merges(String keepId) {
        return list(call("GET", "graph/entities/" + enc(keepId) + "/merges", null, null));
    }

    /** 航迹点（含已保留的航迹段）；时间段最长 24 小时。 */
    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> trackPoints(String trackKey, java.time.Instant from, java.time.Instant to) {
        Map<String, Object> m = map(call("GET", "tracks/" + enc(trackKey) + "/points?from=" + enc(from.toString()) + "&to=" + enc(to.toString()),
                null, null));
        return m.get("points") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    /** 保留一段航迹（告警引用的航迹在原始点到期删除后仍可查看）。 */
    public Map<String, Object> retainTrack(String trackKey, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "tracks/" + enc(trackKey) + "/segments", body, idempotencyKey));
    }

    public List<Map<String, Object>> assessments(String q) {
        return assessments(q, null, null);
    }

    public List<Map<String, Object>> assessments(String q, String likelihood, String confidence) {
        java.util.StringJoiner qs = new java.util.StringJoiner("&", "?", "").setEmptyValue("");
        if (q != null && !q.isBlank()) {
            qs.add("q=" + enc(q));
        }
        if (likelihood != null && !likelihood.isBlank()) {
            qs.add("likelihood=" + enc(likelihood));
        }
        if (confidence != null && !confidence.isBlank()) {
            qs.add("confidence=" + enc(confidence));
        }
        return list(call("GET", "assessments" + qs, null, null));
    }

    public Map<String, Object> assessment(String id) {
        return map(call("GET", "assessments/" + enc(id), null, null));
    }

    public Map<String, Object> createAssessment(Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "assessments", body, idempotencyKey));
    }

    /** 复核依据后更新依据快照（数据服务 {@code POST /assessments/{id}/rebaseline}）。 */
    public Map<String, Object> rebaselineAssessment(String id, Map<String, Object> body, String idempotencyKey) {
        return map(call("POST", "assessments/" + enc(id) + "/rebaseline", body, idempotencyKey));
    }

    public Map<String, Object> updateAssessment(String id, Map<String, Object> body, String idempotencyKey) {
        return map(call("PUT", "assessments/" + enc(id), body, idempotencyKey));
    }

    private JsonNode call(String method, String path, Object body, String idempotencyKey) {
        BasiraContext ctx = ContextHolder.require();
        return tokens.call(token -> {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(base.resolve(path)).timeout(Duration.ofSeconds(30))
                        .header("Authorization", "Bearer " + token).header("X-Basira-Org-Id", ctx.orgId())
                        .header("Accept", "application/json");
                if (ctx.traceId() != null) {
                    b.header("X-Trace-Id", ctx.traceId());
                }
                if (idempotencyKey != null) {
                    b.header("Idempotency-Key", idempotencyKey.length() > 128 ? idempotencyKey.substring(0, 128) : idempotencyKey);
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
                if (r.statusCode() / 100 == 4) {
                    String code = "";
                    String detail = null;
                    try {
                        com.fasterxml.jackson.databind.JsonNode err = json.readTree(r.body());
                        code = err.path("code").asText("");
                        detail = err.hasNonNull("message") ? err.path("message").asText() : null;
                    } catch (IOException ignored) {
                        // 非 JSON 响应
                    }
                    throw new Rejected(r.statusCode(), code, detail);
                }
                if (r.statusCode() / 100 != 2) {
                    throw new BasiraException(BizErrors.DEPENDENCY, Map.of("service", "data", "status", r.statusCode()));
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

    private Map<String, Object> map(JsonNode n) {
        return json.convertValue(n, new TypeReference<Map<String, Object>>() { });
    }

    private List<Map<String, Object>> list(JsonNode n) {
        return json.convertValue(n, new TypeReference<List<Map<String, Object>>>() { });
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static BasiraException unavailable(Exception e) {
        return new BasiraException(BizErrors.DEPENDENCY, List.of(), Map.of("service", "data", "error", e.toString()), e);
    }
}
