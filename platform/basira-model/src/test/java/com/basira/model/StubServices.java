package com.basira.model;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模拟：账号权限服务、业务服务（本体）、数据/知识服务（素材元数据、下载、写入机器层）、
 * OpenAI 兼容的模型服务（按模型名区分提供方，可设置失败方式）。
 */
final class StubServices {

    static final ObjectMapper JSON = new ObjectMapper();
    static final Map<String, List<String>> ROLE_PERMISSIONS = Map.of(
            "ORG_ADMIN", List.of("me.org-external:request", "me.copilot:audit", "me.copilot:use"),
            "REVIEWER", List.of("me.job:submit", "me.job:reprocess", "me.model:invoke", "me.copilot:use", "me.brief:use", "me.voiceprint:read",
                    "me.voiceprint:enroll"),
            "MEMBER", List.of("me.model:invoke", "me.copilot:use", "me.brief:use", "me.voiceprint:read"),
            "PUBLIC_CURATOR", List.of("me.job:submit", "me.job:reprocess", "me.model:invoke"),
            "SYS_ADMIN", List.of("me.config:manage", "me.quota:manage", "me.external:allow"),
            "SEC_ADMIN", List.of("me.org-external:approve"));
    private static final Pattern SEGMENT = Pattern.compile("^\\[(\\d+)] (.*)$", Pattern.MULTILINE);
    private static final Pattern MENTION = Pattern.compile("^(m\\d+) \\| segment (\\d+) \\| (\\S+) \\| (.*)$", Pattern.MULTILINE);

    /** 转写请求中的语种（没有时为空串）；{@link #asrRequiresLanguage} 时按音频适配服务的规则拒绝。 */
    final List<String> asrLanguages = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile boolean asrRequiresLanguage;

    record Asset(String orgId, String sourceType, String mimeType, String language, String classification, byte[] content) {
    }

    /** 问答检索用的素材（以用户令牌访问）。 */
    record Doc(String orgId, String title, String classification, List<String> segments) {
    }

    final Map<String, Doc> docs = new ConcurrentHashMap<>();
    /** 知识库段落：段落 ID → [组织, 标题, 正文]。 */
    final Map<String, String[]> kb = new ConcurrentHashMap<>();
    volatile Map<String, Object> lastEvidenceQuery;
    volatile String lastAssessmentQuery;
    final List<String> userDataCalls = java.util.Collections.synchronizedList(new ArrayList<>());

    record Call(String path, String model, String system, String user) {
    }

    final HttpServer server;
    volatile Map<String, Object> ontology;
    final Map<String, Asset> assets = new ConcurrentHashMap<>();
    /** 服务令牌读取的转写段（素材 → 段），声纹登记按说话人标签取时间范围。 */
    final Map<String, List<Map<String, Object>>> serviceSegments = new ConcurrentHashMap<>();
    final java.util.concurrent.atomic.AtomicInteger asrCalls = new java.util.concurrent.atomic.AtomicInteger();
    /** 人工修订转写（数据服务 GET /assets/{id}/transcript）、当前说话人。 */
    final Map<String, Map<String, Object>> transcripts = new java.util.concurrent.ConcurrentHashMap<>();
    final Map<String, List<Map<String, Object>>> serviceSpeakers = new java.util.concurrent.ConcurrentHashMap<>();
    /** 声纹提取收到的请求：说话人 → 时间范围（JSON 文本）。 */
    final List<String> voiceprintRequests = new java.util.concurrent.CopyOnWriteArrayList<>();
    final Map<String, Map<String, Object>> machineResults = new ConcurrentHashMap<>();
    final List<Call> calls = Collections.synchronizedList(new ArrayList<>());
    /** 模型名 → 失败方式：FAIL（500）、GARBAGE（不是 JSON） */
    final Map<String, String> failures = new ConcurrentHashMap<>();
    /** 最近一次模型调用的 Authorization 头。 */
    volatile String lastAuthorization;
    /** 模型调用的 Upgrade 请求头：应为空（vLLM 的 uvicorn 对 h2c 升级请求会丢掉请求体，返回 400）。 */
    volatile String lastUpgrade;
    /** 最近一次 JSON 请求体（对话、向量），用于检查附加请求参数。 */
    volatile String lastJsonBody;
    /** 最近一次向量请求体。 */
    volatile String lastEmbedBody;
    /** 设置后，第一次调用该模型时阻塞到 release 计数归零。 */
    /** 大于 0 时，下几次实体抽取请求回复空结果（模拟模型偶发的空输出）。 */
    /** 收到的每张 OCR 图片是否为 JPEG。 */
    final List<Boolean> ocrImages = new java.util.concurrent.CopyOnWriteArrayList<>();
    final java.util.concurrent.atomic.AtomicInteger emptyEntityReplies = new java.util.concurrent.atomic.AtomicInteger();
    /** 大于 0 时，实体抽取只回答第一段就收尾（模型中途结束列表的常见偏差），每次减 1。 */
    final java.util.concurrent.atomic.AtomicInteger firstSegmentEntityReplies = new java.util.concurrent.atomic.AtomicInteger();
    final List<String> entityRequests = new java.util.concurrent.CopyOnWriteArrayList<>();
    volatile String blockModel;
    volatile CountDownLatch blocked;
    volatile CountDownLatch release;

    StubServices(RSAKey key) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        server.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            try {
                if (path.equals("/.well-known/jwks.json")) {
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
                    rp.put("PUBLIC:PUBLIC_CURATOR", ROLE_PERMISSIONS.get("PUBLIC_CURATOR"));
                    rp.put("ROLE-SYS_ADMIN", ROLE_PERMISSIONS.get("SYS_ADMIN"));
                    rp.put("ROLE-SEC_ADMIN", ROLE_PERMISSIONS.get("SEC_ADMIN"));
                    ok(ex, Map.of("version", 1, "role_permissions", rp));
                } else if (path.matches("/internal/accounts/[^/]+/authz")) {
                    ok(ex, Map.of("authz_version", 1, "status", "ACTIVE"));
                } else if (path.equals("/internal/permissions/register")) {
                    ok(ex, Map.of("snapshot_version", 1));
                } else if (path.startsWith("/internal/ontology/")) {
                    if (ontology == null) {
                        send(ex, 503, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                    } else {
                        ok(ex, ontology);
                    }
                } else if (path.startsWith("/data/")) {
                    data(ex, path.substring("/data/".length()));
                } else if (path.startsWith("/blob/")) {
                    Asset a = assets.get(path.substring("/blob/".length()));
                    send(ex, a == null ? 404 : 200, "application/octet-stream", a == null ? new byte[0] : a.content());
                } else if (path.startsWith("/v1/")) {
                    model(ex, path.substring("/v1/".length()));
                } else {
                    send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                send(ex, 500, "text/plain", e.toString().getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
    }

    // ---------------------------------------------------------------- 数据/知识服务

    private void data(HttpExchange ex, String path) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (auth != null && !auth.equals("Bearer svc-token")) {
            userData(ex, path, auth);
            return;
        }
        String org = ex.getRequestHeaders().getFirst("X-Basira-Org-Id");
        String[] p = path.split("/");
        if (path.startsWith("graph/entities/")) {
            if ("ENT-P1".equals(p[2]) && "ORG-A".equals(org)) {
                ok(ex, Map.of("id", "ENT-P1", "type", "person", "label", "Abu Khalil", "state", "active"));
            } else {
                send(ex, 404, "application/json", "{\"code\":\"DATA-NOTFOUND-0002\"}".getBytes(StandardCharsets.UTF_8));
            }
            return;
        }
        Asset a = p.length > 1 ? assets.get(p[1]) : null;
        // 数据服务按组织隔离：其他组织（公共数据除外）看不到
        if (a == null || !(a.orgId().equals(org) || "PUBLIC".equals(a.orgId()))) {
            send(ex, 404, "application/json", "{\"code\":\"DATA-NOTFOUND-0001\"}".getBytes(StandardCharsets.UTF_8));
            return;
        }
        if (p.length == 2 && "GET".equals(ex.getRequestMethod())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", p[1]);
            m.put("org_id", a.orgId());
            m.put("source_type", a.sourceType());
            m.put("mime_type", a.mimeType());
            m.put("language", a.language());
            m.put("classification", a.classification());
            m.put("status", "STORED");
            if (transcripts.containsKey(p[1])) {
                m.put("transcript_version", transcripts.get(p[1]).get("version"));
            }
            ok(ex, m);
        } else if (p.length == 3 && p[2].equals("transcript")) {
            if (transcripts.containsKey(p[1])) {
                ok(ex, transcripts.get(p[1]));
            } else {
                send(ex, 404, "application/json", "{\"code\":\"DATA-NOTFOUND-0002\"}".getBytes(StandardCharsets.UTF_8));
            }
        } else if (p.length == 3 && p[2].equals("speakers")) {
            ok(ex, serviceSpeakers.getOrDefault(p[1], List.of()));
        } else if (p.length == 3 && p[2].equals("segments")) {
            ok(ex, serviceSegments.getOrDefault(p[1], List.of()));
        } else if (p.length == 3 && p[2].equals("download-url")) {
            // 与数据服务相同：要了 url_scope=internal 才给内网地址；对外地址在测试中访问不到
            String q = ex.getRequestURI().getRawQuery();
            String base = q != null && q.contains("url_scope=internal") ? uri() : "http://public.invalid";
            ok(ex, Map.of("url", base + "/blob/" + p[1], "expires_at", "2099-01-01T00:00:00Z"));
        } else if (p.length == 4 && p[2].equals("machine-results") && "PUT".equals(ex.getRequestMethod())) {
            if (!a.orgId().equals(org)) {
                send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            Map<String, Object> body = JSON.readValue(ex.getRequestBody(), new TypeReference<>() { });
            body.put("_asset_id", p[1]);
            machineResults.put(p[3], body);
            ok(ex, Map.of("asset_id", p[1], "task_id", p[3], "superseded_tasks", List.of()));
        } else {
            send(ex, 404, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
        }
    }

    /** 用户令牌：组织取自令牌（数据服务的行级安全）。混合检索返回“语义检索不可用”，关键词检索按子串匹配。 */
    @SuppressWarnings("unchecked")
    private void userData(HttpExchange ex, String path, String auth) throws IOException {
        String payload = new String(java.util.Base64.getUrlDecoder().decode(auth.substring(7).split("\\.")[1]), StandardCharsets.UTF_8);
        String org = (String) JSON.readValue(payload, Map.class).get("org_id");
        userDataCalls.add(ex.getRequestMethod() + " " + path + " " + org);
        if (path.equals("kb/search")) {
            Map<String, Object> body = JSON.readValue(ex.getRequestBody(), Map.class);
            List<String> words = java.util.Arrays.stream(body.get("q").toString().toLowerCase().split("\\W+"))
                    .filter(w -> w.length() >= 4).toList();
            List<Map<String, Object>> items = new ArrayList<>();
            kb.forEach((id, k) -> {
                if ((k[0].equals(org) || "PUBLIC".equals(k[0])) && words.stream().anyMatch(w -> k[2].toLowerCase().contains(w))) {
                    items.add(Map.of("chunk_id", id, "document_id", "KB-" + id, "title", k[1], "text", k[2],
                            "classification", "INTERNAL"));
                }
            });
            ok(ex, Map.of("items", items, "mode", "keyword"));
            return;
        }
        if (path.equals("search")) {
            Map<String, Object> body = JSON.readValue(ex.getRequestBody(), Map.class);
            if ("hybrid".equals(body.get("mode"))) {
                send(ex, 503, "application/json", "{\"code\":\"DATA-UNAVAIL-0003\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String q = body.get("q").toString().toLowerCase();
            List<Map<String, Object>> items = new ArrayList<>();
            docs.forEach((id, d) -> {
                if ((d.orgId().equals(org) || "PUBLIC".equals(d.orgId()))
                        && d.segments().stream().anyMatch(s -> s.toLowerCase().contains(q))) {
                    items.add(Map.of("asset_id", id, "title", d.title(), "classification", d.classification(), "snippet", q));
                }
            });
            ok(ex, Map.of("items", items, "has_more", false));
            return;
        }
        String[] p = path.split("/");
        if (p.length == 3 && p[0].equals("assets") && p[2].equals("segments")) {
            Doc d = docs.get(p[1]);
            if (d == null || !(d.orgId().equals(org) || "PUBLIC".equals(d.orgId()))) {
                send(ex, 404, "application/json", "{\"code\":\"DATA-NOTFOUND-0001\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            List<Map<String, Object>> segs = new ArrayList<>();
            for (int i = 0; i < d.segments().size(); i++) {
                segs.add(Map.of("id", p[1] + "-S" + i, "seq", i, "text", d.segments().get(i), "page", i + 1));
            }
            ok(ex, segs);
            return;
        }
        if (p.length == 2 && p[0].equals("assets") && docs.containsKey(p[1]) && docs.get(p[1]).orgId().equals(org)) {
            Doc d = docs.get(p[1]);
            ok(ex, Map.of("id", p[1], "title", d.title(), "classification", d.classification()));
            return;
        }
        // AI 研判摘要：ENT-2、两条关系、证据批量查询、已有结论
        if (path.equals("graph/entities/ENT-2") && "ORG-A".equals(org)) {
            ok(ex, Map.of("id", "ENT-2", "type", "organization", "label", "Red Fleet", "tier", "CANDIDATE", "state", "active"));
            return;
        }
        if (path.startsWith("graph/relations/REL-") && "ORG-A".equals(org)) {
            String id = path.substring("graph/relations/".length());
            if (id.equals("REL-1") || id.equals("REL-2")) {
                ok(ex, Map.of("id", id, "type", "operated_by", "source_entity_id", "ENT-1", "target_entity_id",
                        id.equals("REL-1") ? "ENT-2" : "ENT-9", "tier", "CANDIDATE", "state", "system_discovered",
                        "corroboration_strength", id.equals("REL-1") ? "mid" : "weak"));
                return;
            }
        }
        if (path.equals("graph/evidence:query")) {
            Map<String, Object> body = JSON.readValue(ex.getRequestBody(), Map.class);
            lastEvidenceQuery = body;
            ok(ex, Map.of("relations", Map.of("REL-1", Map.of("total", 4, "items", List.of(Map.of("source_family", "osint",
                    "asset_title", "Port bulletin", "captured_at", "2026-12-20T08:00:00Z", "snippet", "Red Fleet operates Ever Given",
                    "classification", "CONFIDENTIAL")))), "entities", Map.of()));
            return;
        }
        if (path.equals("assessments") && "ORG-A".equals(org)) {
            lastAssessmentQuery = ex.getRequestURI().getRawQuery();
            ok(ex, List.of(Map.of("id", "ASM-1", "title", "Red Fleet logistics", "statement", "Red Fleet runs tankers out of Tartus.",
                    "state", "verified", "valid_until", "2027-03-01T00:00:00Z")));
            return;
        }
        if (path.equals("graph/entities/ENT-1") && "ORG-A".equals(org)) {
            ok(ex, Map.of("entity", Map.of("id", "ENT-1", "type", "vessel", "label", "Ever Given", "identifiers", Map.of("mmsi", "412345678"),
                    "tier", "TRUSTED", "state", "active")));
            return;
        }
        send(ex, 404, "application/json", "{\"code\":\"DATA-NOTFOUND-0002\"}".getBytes(StandardCharsets.UTF_8));
    }

    // ---------------------------------------------------------------- 模型服务

    @SuppressWarnings("unchecked")
    private void model(HttpExchange ex, String path) throws Exception {
        lastAuthorization = ex.getRequestHeaders().getFirst("Authorization");
        lastUpgrade = ex.getRequestHeaders().getFirst("Upgrade");
        byte[] raw = ex.getRequestBody().readAllBytes();
        if (raw.length > 0 && raw[0] == '{') {
            lastJsonBody = new String(raw, StandardCharsets.UTF_8);
            if (path.equals("embeddings")) {
                lastEmbedBody = lastJsonBody;
            }
        }
        if (path.equals("images/ocr")) {
            // 文字识别：每张图片返回两个版面块（中文折行、英文折行），记录收到的图片大小
            String body = new String(raw, StandardCharsets.ISO_8859_1);
            Matcher m = Pattern.compile("name=\"model\"\r\n\r\n([^\r]+)").matcher(body);
            String model = m.find() ? m.group(1) : "?";
            calls.add(new Call(path, model, null, null));
            ocrImages.add(body.contains("\u00ff\u00d8\u00ff"));
            if (fail(ex, model)) {
                return;
            }
            send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of("model", model, "pages", List.of(Map.of("blocks", List.of(
                    Map.of("lines", List.of("海鹰号在南海", "关闭识别系统。"), "confidence", 0.9),
                    Map.of("lines", List.of("Red Fleet left", "the port."), "confidence", 0.7)))))));
            return;
        }
        if (path.equals("audio/voiceprints")) {
            // 声纹：S1 与登记样本（从 0 秒开始）相似，S2 不同
            String body = new String(raw, StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("name=\"model\"\r\n\r\n([^\r]+)").matcher(body);
            String model = m.find() ? m.group(1) : "?";
            Matcher sm = Pattern.compile("name=\"segments\"\r\n\r\n([^\r]+)").matcher(body);
            List<Map<String, Object>> segs = sm.find() ? JSON.readValue(sm.group(1), new TypeReference<>() { }) : List.of();
            voiceprintRequests.add(sm.group(1));
            calls.add(new Call(path, model, null, null));
            if (fail(ex, model)) {
                return;
            }
            Map<String, List<Double>> vectors = Map.of("S1", List.of(0.98, 0.1, 0.0), "S2", List.of(0.0, 1.0, 0.0));
            List<Map<String, Object>> speakers = new ArrayList<>();
            java.util.Set<String> seen = new java.util.LinkedHashSet<>();
            segs.forEach(s -> seen.add((String) s.get("speaker")));
            for (String sp : seen) {
                List<Double> v = sp.equals("ENROLL")
                        ? (((Number) segs.get(0).get("start_ms")).longValue() == 0 ? List.of(1.0, 0.0, 0.0) : List.of(0.0, 0.0, 1.0))
                        : vectors.getOrDefault(sp, List.of(0.5, 0.5, 0.5));
                speakers.add(Map.of("speaker", sp, "embedding", v, "duration_ms", 5000));
            }
            send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of("model", model, "speakers", speakers)));
            return;
        }
        if (path.equals("audio/transcriptions")) {
            asrCalls.incrementAndGet();
            String body = new String(raw, StandardCharsets.ISO_8859_1);
            Matcher m = Pattern.compile("name=\"model\"\r\n\r\n([^\r]+)").matcher(body);
            String model = m.find() ? m.group(1) : "?";
            calls.add(new Call(path, model, null, null));
            if (fail(ex, model)) {
                return;
            }
            Matcher lm = Pattern.compile("name=\"language\"\r\n\r\n([^\r]+)").matcher(body);
            String lang = lm.find() ? lm.group(1) : null;
            asrLanguages.add(lang == null ? "" : lang);
            if (asrRequiresLanguage && !body.contains("diarized_json")) {
                // 音频适配服务：不猜语种
                String code = lang == null ? "language_required"
                        : Set.of("zh", "en", "ar", "ru", "fa", "ur").contains(lang) ? null : "unsupported_language";
                if (code != null) {
                    send(ex, 400, "application/json", JSON.writeValueAsBytes(Map.of("error",
                            Map.of("code", code, "message", "language", "type", "invalid_request_error"))));
                    return;
                }
            }
            if (body.contains("diarized_json")) {
                send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of("segments", List.of(
                        Map.of("speaker", "S1", "start", 0.0, "end", 4.0, "text", "a"),
                        Map.of("speaker", "S2", "start", 4.0, "end", 8.0, "text", "b"),
                        Map.of("speaker", "S1", "start", 8.0, "end", 12.5, "text", "c")))));
                return;
            }
            send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of("language", "arabic", "duration", 12.5,
                    "segments", List.of(Map.of("start", 0.0, "end", 4.2, "text", " سفينة Ever Given قرب الميناء", "avg_logprob", -0.1),
                            Map.of("start", 4.2, "end", 12.5, "text", " Red Fleet تتحرك", "avg_logprob", -0.3)))));
            return;
        }
        Map<String, Object> req = JSON.readValue(raw, new TypeReference<>() { });
        String model = String.valueOf(req.get("model"));
        if (path.equals("embeddings")) {
            calls.add(new Call(path, model, null, null));
            if (fail(ex, model)) {
                return;
            }
            List<String> input = (List<String>) req.get("input");
            List<Map<String, Object>> data = new ArrayList<>();
            for (int i = 0; i < input.size(); i++) {
                data.add(Map.of("index", i, "embedding", List.of(0.1 * (i + 1), 0.2, 0.3)));
            }
            send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of("data", data, "usage", Map.of("total_tokens", 7))));
            return;
        }
        List<Map<String, String>> messages = (List<Map<String, String>>) req.get("messages");
        String system = messages.get(0).get("content");
        String user = messages.get(1).get("content");
        calls.add(new Call(path, model, system, user));
        if (model.equals(blockModel) && release != null) {
            blockModel = null;
            blocked.countDown();
            release.await(30, TimeUnit.SECONDS);
        }
        if (fail(ex, model)) {
            return;
        }
        if (system.contains("draft intelligence assessments")) {
            // AI 研判摘要：第二条判断把候选关系说成已核实、没有可能性用语；第三条没有引用；S9 不存在
            String answer = "[[BLUF]]\nEver Given is likely operated by Red Fleet [S2].\n[[KEY_JUDGMENTS]]\n"
                    + "- likely Ever Given is operated by Red Fleet [S2][S5]\n- Ever Given has been verified as Red Fleet's vessel [S2].\n"
                    + "- very likely it will return to Tartus\n[[EVIDENCE]]\nSingle source [S2], invented [S9].\n[[COUNTER]]\nNone.\n"
                    + "[[ALTERNATIVES]]\nA charter arrangement.\n[[GAPS]]\n- Ownership records => check the ship registry\n";
            send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", answer))),
                    "usage", Map.of("total_tokens", 300))));
            return;
        }
        if (system.contains("follow-up questions about an intelligence assessment")) {
            send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", "The registry is not in the sources [S1]."))),
                    "usage", Map.of("total_tokens", 40))));
            return;
        }
        if (system.contains("assistant for intelligence analysts")) {
            // 问答：普通 JSON 响应（不流式），回答中有一个虚构的引用 S9
            String answer = "Ever Given arrived at Tartus [S1]. It may leave soon [S9].";
            send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of(
                    "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", answer))),
                    "usage", Map.of("total_tokens", 42))));
            return;
        }
        if (system.contains("draft sections") && Boolean.TRUE.equals(req.get("stream"))) {
            // 起草：SSE 流式
            StringBuilder sse = new StringBuilder();
            for (String piece : List.of("The vessel Ever Given ", "(MMSI 412345678) [S1] ", "called at Tartus [S2].")) {
                sse.append("data: ").append(JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta", Map.of("content", piece))))))
                        .append("\n\n");
            }
            sse.append("data: ").append(JSON.writeValueAsString(Map.of("choices", List.of(), "usage", Map.of("total_tokens", 77))))
                    .append("\n\ndata: [DONE]\n\n");
            send(ex, 200, "text/event-stream", sse.toString().getBytes(StandardCharsets.UTF_8));
            return;
        }
        Object content;
        if (system.contains("translator")) {
            List<Map<String, Object>> segs = new ArrayList<>();
            Matcher m = SEGMENT.matcher(user);
            while (m.find()) {
                // 按提示词中的目标语言加前缀，便于测试区分各语言译文
                String prefix = system.contains("(ar)") ? "ترجمة：" : system.contains("(en)") ? "EN：" : "译文：";
                segs.add(Map.of("seq", Integer.parseInt(m.group(1)), "text", prefix + m.group(2)));
            }
            content = Map.of("segments", segs);
        } else if (system.contains("named entities") && emptyEntityReplies.getAndUpdate(x -> Math.max(0, x - 1)) > 0) {
            content = Map.of("mentions", List.of());
        } else if (system.contains("named entities")) {
            entityRequests.add(user);
            boolean firstOnly = firstSegmentEntityReplies.getAndUpdate(x -> Math.max(0, x - 1)) > 0;
            List<Map<String, Object>> ms = new ArrayList<>();
            Matcher m = SEGMENT.matcher(user);
            int segs = 0;
            while (m.find() && !(firstOnly && segs++ > 0)) {
                int seq = Integer.parseInt(m.group(1));
                String text = m.group(2);
                if (text.contains("Ever Given")) {
                    ms.add(Map.of("seq", seq, "text", "Ever Given", "type", "vessel", "identifiers",
                            Map.of("mmsi", "412 345 678", "Bad Type!", "x"), "confidence", 0.9,
                            // 属性：只保留本体定义的、合格的值（船旗 IR）；未定义的、识别码、类型不符的丢弃
                            "properties", Map.of("flag", "IR", "colour", "red", "mmsi", "412345678", "tonnage", "heavy")));
                }
                if (text.contains("Red Fleet")) {
                    ms.add(Map.of("seq", seq, "text", "Red Fleet", "type", "org", "confidence", 0.8));
                }
                // 模型把提及标到前一段的序号上（常见偏差）：应在同一块的其他段里找到并改正
                if (text.contains("Blue Harbour") && seq > 0) {
                    ms.add(Map.of("seq", seq - 1, "text", "Blue Harbour", "type", "organization", "confidence", 0.8));
                }
                // 原文中没有的（编造）和不在本体中的类型：应被丢弃
                ms.add(Map.of("seq", seq, "text", "Ghost Ship", "type", "vessel"));
                ms.add(Map.of("seq", seq, "text", text.substring(0, Math.min(3, text.length())), "type", "spaceship"));
            }
            content = Map.of("mentions", ms);
        } else if (system.contains("relations")) {
            List<Map<String, Object>> as = new ArrayList<>();
            Matcher m = MENTION.matcher(user);
            String vessel = null;
            String org = null;
            while (m.find()) {
                if (m.group(3).equals("vessel")) {
                    vessel = m.group(1);
                }
                if (m.group(3).equals("organization")) {
                    org = m.group(1);
                }
            }
            if (vessel != null && org != null) {
                // 提示词里列出了手法词表时给出手法：词表外的、停用的、重复的应被丢弃
                as.add(Map.of("subject", vessel, "object", org, "type", "operated_by", "seq", 0, "snippet", "Ever Given … Red Fleet",
                        "confidence", 0.7, "methods", system.contains("- transponder_off: an aircraft switches off its transponder")
                                && !system.contains("retired_tag")
                                ? List.of("transponder_off", "made_up", "retired_tag", "transponder_off") : List.of()));
                as.add(Map.of("subject", vessel, "object", org, "type", "teleports_to", "seq", 0));
                as.add(Map.of("subject", vessel, "object", "m99", "type", "operated_by", "seq", 0));
                // 主客体类型颠倒（organization operated_by vessel）：不符合本体约束，应被丢弃
                as.add(Map.of("subject", org, "object", vessel, "type", "operated_by", "seq", 0));
            }
            content = Map.of("assertions", as);
        } else if (system.contains("fact checker")) {
            // 事实检测：引用不存在的编号、同时支持和矛盾、空声明都应被校验掉
            content = user.contains("NO-CLAIMS") ? Map.of("claims", List.of()) : Map.of("claims", List.of(
                    Map.of("claim", system.contains("Modern Standard Arabic") ? "رست السفينة" : "船只靠港", "supported_by", List.of("S1", " S9"),
                            "contradicted_by", List.of(), "note", "S1 同样报道"),
                    Map.of("claim", "两人死亡", "supported_by", List.of("S1"), "contradicted_by", List.of("S1", "S2")),
                    Map.of("claim", " ", "supported_by", List.of("S1"))));
        } else if (system.contains("summaries")) {
            // 按系统提示中的目标语言回答：提示中只有语言代码时模型不会改用该语言
            content = Map.of("summary", system.contains("Modern Standard Arabic") ? "ملخص: رست السفينة في الميناء." : "摘要：船只靠港。");
        } else {
            content = Map.of();
        }
        String text = JSON.writeValueAsString(content);
        if ("GARBAGE".equals(failures.get(model))) {
            text = "Sure! Here is the answer you asked for.";
        }
        send(ex, 200, "application/json", JSON.writeValueAsBytes(Map.of(
                "choices", List.of(Map.of("message", Map.of("role", "assistant", "content", "```json\n" + text + "\n```"))),
                "usage", Map.of("total_tokens", 100))));
    }

    private boolean fail(HttpExchange ex, String model) throws IOException {
        if ("THROTTLE".equals(failures.get(model))) {
            // 云服务限流：429 + Retry-After
            ex.getResponseHeaders().add("Retry-After", "2");
            send(ex, 429, "application/json", "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8));
            return true;
        }
        if ("FAIL".equals(failures.get(model))) {
            send(ex, 500, "application/json", "{}".getBytes(StandardCharsets.UTF_8));
            return true;
        }
        if ("CENSOR200".equals(failures.get(model))) {
            // 以 HTTP 200 + finish_reason=content_filter 表示的拒绝（评审 Z09）
            send(ex, 200, "application/json", ("{\"choices\":[{\"index\":0,\"finish_reason\":\"content_filter\","
                    + "\"message\":{\"role\":\"assistant\",\"content\":\"\"}}]}").getBytes(StandardCharsets.UTF_8));
            return true;
        }
        if ("CENSOR".equals(failures.get(model))) {
            // 云服务的内容审核拒绝（讯飞 MaaS 的格式）
            send(ex, 400, "application/json", "{\"error\":{\"code\":10013,\"message\":\"content not allowed\"}}"
                    .getBytes(StandardCharsets.UTF_8));
            return true;
        }
        return false;
    }

    long calls(String model) {
        synchronized (calls) {
            return calls.stream().filter(c -> c.model().equals(model)).count();
        }
    }

    String uri() {
        return "http://localhost:" + server.getAddress().getPort();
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
