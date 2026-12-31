package com.basira.model.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * OpenAI 兼容协议（4.1）：{@code /v1/chat/completions}、{@code /v1/embeddings}、{@code /v1/audio/transcriptions}。
 * {@code endpoint} 是到 {@code /v1} 为止的基础地址。外部提供方经出口代理访问（11 章）。
 * 不记录请求和响应正文（7 章“日志中的内容”）。
 */
public class OpenAiCompatibleClient implements ModelClient {

    private final ObjectMapper json;
    private final CredentialStore credentials;
    private final HttpClient internal;
    private final HttpClient external;

    public OpenAiCompatibleClient(ObjectMapper json, CredentialStore credentials, String egressProxy) {
        this.json = json;
        this.credentials = credentials;
        // 固定 HTTP/1.1：默认的 HTTP/2 在明文 http:// 上会先发 h2c 升级请求，部分推理服务（如 vLLM 的 uvicorn）
        // 处理升级时丢掉请求体并返回 400
        this.internal = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        HttpClient.Builder ext = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER);
        if (egressProxy != null && !egressProxy.isBlank()) {
            String[] hp = egressProxy.trim().split(":");
            ext.proxy(ProxySelector.of(new InetSocketAddress(hp[0], Integer.parseInt(hp[1]))));
        }
        this.external = ext.build();
    }

    @Override
    public Chat chat(Provider p, String system, String user, Map<String, Object> jsonSchema, Duration timeout) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", p.modelName());
        body.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
        body.put("temperature", 0);
        if (jsonSchema != null) {
            body.put("response_format", Map.of("type", "json_schema",
                    "json_schema", Map.of("name", "result", "schema", jsonSchema, "strict", true)));
        }
        JsonNode r = post(p, "chat/completions", jsonBody(p.withExtras(body)), "application/json", timeout);
        // 有的服务以 HTTP 200 加 finish_reason=content_filter 表示内容审核拒绝（评审 Z09），内容为空或被截断
        String finish = r.path("choices").path(0).path("finish_reason").asText("");
        if (contentRejectionCodes.contains(finish)) {
            throw ModelCallException.contentRejected("content rejected by provider (finish_reason " + finish + ")");
        }
        JsonNode content = r.path("choices").path(0).path("message").path("content");
        if (!content.isTextual()) {
            throw ModelCallException.provider("BAD_RESPONSE", "chat response without content");
        }
        return new Chat(content.asText(), r.path("usage").path("total_tokens").asLong(0));
    }

    @Override
    public Embeddings embed(Provider p, List<String> texts, Duration timeout) {
        JsonNode r = post(p, "embeddings", jsonBody(p.withExtras(Map.of("model", p.modelName(), "input", texts))), "application/json",
                timeout);
        JsonNode data = r.path("data");
        if (!data.isArray() || data.size() != texts.size()) {
            throw ModelCallException.provider("BAD_RESPONSE", "embedding count mismatch");
        }
        float[][] out = new float[texts.size()][];
        for (JsonNode d : data) {
            int idx = d.path("index").asInt(-1);
            JsonNode v = d.path("embedding");
            if (idx < 0 || idx >= out.length || !v.isArray() || v.isEmpty()) {
                throw ModelCallException.provider("BAD_RESPONSE", "bad embedding item");
            }
            float[] f = new float[v.size()];
            for (int i = 0; i < f.length; i++) {
                f[i] = (float) v.get(i).asDouble();
            }
            out[idx] = f;
        }
        List<float[]> vectors = new ArrayList<>(List.of(out));
        if (vectors.contains(null)) {
            throw ModelCallException.provider("BAD_RESPONSE", "missing embedding");
        }
        return new Embeddings(vectors, r.path("usage").path("total_tokens").asLong(0));
    }

    @Override
    public Transcript transcribe(Provider p, byte[] audio, String fileName, String language, Duration timeout) {
        String boundary = "----basira" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        part(b, boundary, "model", p.modelName());
        part(b, boundary, "response_format", "verbose_json");
        if (language != null) {
            part(b, boundary, "language", language);
        }
        String safeName = fileName == null ? "audio" : fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        b.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + safeName
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        b.writeBytes(audio);
        b.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        JsonNode r = post(p, "audio/transcriptions", b.toByteArray(), "multipart/form-data; boundary=" + boundary, timeout);
        List<Map<String, Object>> segments = new ArrayList<>();
        JsonNode segs = r.path("segments");
        if (segs.isArray() && !segs.isEmpty()) {
            for (JsonNode s : segs) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("text", s.path("text").asText("").strip());
                m.put("start_ms", Math.round(s.path("start").asDouble(0) * 1000));
                m.put("end_ms", Math.round(s.path("end").asDouble(0) * 1000));
                if (s.path("speaker").isTextual()) {
                    m.put("speaker_label", s.path("speaker").asText()); // 转写服务自带说话人分离时
                }
                if (s.has("avg_logprob")) {
                    m.put("confidence", Math.max(0, Math.min(1, Math.exp(s.path("avg_logprob").asDouble()))));
                }
                segments.add(m);
            }
        } else if (r.path("text").isTextual()) {
            segments.add(new LinkedHashMap<>(Map.of("text", r.path("text").asText().strip())));
        } else {
            throw ModelCallException.provider("BAD_RESPONSE", "transcription without text");
        }
        String lang = r.path("language").isTextual() ? r.path("language").asText() : null;
        return new Transcript(lang, r.path("duration").asDouble(0), segments);
    }

    /**
     * 图片文字识别（Basira OCR 适配协议，与引擎无关）：{@code POST /v1/images/ocr}，表单字段 {@code model}、{@code file}；
     * 返回 {@code {"model", "pages": [{"blocks": [{"lines": [...], "confidence"}]}]}}，版面块已按阅读顺序排列。
     * 各家 OCR 引擎由适配服务转成这个协议。
     */
    @Override
    public List<OcrBlock> ocr(Provider p, byte[] image, String fileName, Duration timeout) {
        String boundary = "----basira" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        part(b, boundary, "model", p.modelName());
        file(b, boundary, fileName, image);
        JsonNode r = post(p, "images/ocr", b.toByteArray(), "multipart/form-data; boundary=" + boundary, timeout);
        if (!r.path("pages").isArray()) {
            throw ModelCallException.provider("BAD_RESPONSE", "ocr response without pages");
        }
        List<OcrBlock> out = new ArrayList<>();
        for (JsonNode page : r.path("pages")) {
            for (JsonNode block : page.path("blocks")) {
                List<String> lines = new ArrayList<>();
                for (JsonNode l : block.path("lines")) {
                    String t = l.asText("").strip();
                    if (!t.isEmpty()) {
                        lines.add(t.length() > 4000 ? t.substring(0, 4000) : t);
                    }
                }
                if (!lines.isEmpty()) {
                    JsonNode c = block.path("confidence");
                    out.add(new OcrBlock(lines, c.isNumber() ? c.asDouble() : null));
                }
            }
        }
        return out;
    }

    /**
     * 说话人分离：{@code POST /v1/audio/transcriptions}，{@code response_format=diarized_json}（OpenAI 兼容的带说话人转写），
     * 只取 {@code segments[].speaker/start/end}。
     */
    @Override
    public List<Turn> diarize(Provider p, byte[] audio, String fileName, Duration timeout) {
        String boundary = "----basira" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        part(b, boundary, "model", p.modelName());
        part(b, boundary, "response_format", "diarized_json");
        part(b, boundary, "chunking_strategy", "auto");
        file(b, boundary, fileName, audio);
        JsonNode r = post(p, "audio/transcriptions", b.toByteArray(), "multipart/form-data; boundary=" + boundary, timeout);
        if (!r.path("segments").isArray()) {
            throw ModelCallException.provider("BAD_RESPONSE", "diarization without segments");
        }
        List<Turn> out = new ArrayList<>();
        for (JsonNode s : r.path("segments")) {
            String speaker = s.path("speaker").asText("").strip();
            long start = Math.round(s.path("start").asDouble(-1) * 1000);
            long end = Math.round(s.path("end").asDouble(-1) * 1000);
            if (!speaker.isEmpty() && start >= 0 && end > start) {
                out.add(new Turn(speaker.length() > 32 ? speaker.substring(0, 32) : speaker, start, end));
            }
        }
        return out;
    }

    /**
     * 声纹提取（Basira 声纹适配协议，与引擎无关）：{@code POST /v1/audio/voiceprints}，表单字段 {@code model}、{@code file}、
     * {@code segments}（JSON：{@code [{"speaker", "start_ms", "end_ms"}]}）；返回
     * {@code {"model", "speakers": [{"speaker", "embedding": [...], "duration_ms"}]}}。各家声纹引擎由一个薄适配服务转成这个协议。
     */
    @Override
    public List<Voiceprint> voiceprints(Provider p, byte[] audio, String fileName, List<Turn> turns, Duration timeout) {
        String boundary = "----basira" + UUID.randomUUID().toString().replace("-", "");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        part(b, boundary, "model", p.modelName());
        List<Map<String, Object>> segs = new ArrayList<>();
        for (Turn t : turns) {
            segs.add(Map.of("speaker", t.speaker(), "start_ms", t.startMs(), "end_ms", t.endMs()));
        }
        part(b, boundary, "segments", new String(jsonBody(segs), StandardCharsets.UTF_8));
        file(b, boundary, fileName, audio);
        JsonNode r = post(p, "audio/voiceprints", b.toByteArray(), "multipart/form-data; boundary=" + boundary, timeout);
        if (!r.path("speakers").isArray()) {
            throw ModelCallException.provider("BAD_RESPONSE", "voiceprint response without speakers");
        }
        List<Voiceprint> out = new ArrayList<>();
        Integer dims = null;
        for (JsonNode s : r.path("speakers")) {
            JsonNode e = s.path("embedding");
            if (!s.path("speaker").isTextual() || !e.isArray() || e.isEmpty() || e.size() > 4096) {
                throw ModelCallException.provider("BAD_RESPONSE", "invalid voiceprint");
            }
            if (dims != null && dims != e.size()) {
                throw ModelCallException.provider("BAD_RESPONSE", "voiceprint dimensions differ");
            }
            dims = e.size();
            float[] v = new float[e.size()];
            for (int i = 0; i < v.length; i++) {
                double d = e.get(i).asDouble(Double.NaN);
                if (!Double.isFinite(d)) {
                    throw ModelCallException.provider("BAD_RESPONSE", "invalid voiceprint value");
                }
                v[i] = (float) d;
            }
            out.add(new Voiceprint(s.path("speaker").asText(), v, s.path("duration_ms").asLong(0)));
        }
        return out;
    }

    private static void file(ByteArrayOutputStream b, String boundary, String fileName, byte[] audio) {
        String safeName = fileName == null ? "audio" : fileName.replaceAll("[^A-Za-z0-9._-]", "_");
        b.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + safeName
                + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        b.writeBytes(audio);
        b.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private byte[] jsonBody(Object body) {
        try {
            return json.writeValueAsBytes(body);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void part(ByteArrayOutputStream b, String boundary, String name, String value) {
        b.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name + "\"\r\n\r\n" + value + "\r\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 流式对话（{@code stream: true}，服务端按 SSE 返回 {@code data: {...choices[0].delta.content...}}，以 {@code data: [DONE]} 结束）。
     * 推理服务不支持流式、直接返回完整 JSON 时按普通响应处理。
     */
    @Override
    public Chat chatStream(Provider p, String system, String user, Duration timeout, java.util.function.Consumer<String> onDelta) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", p.modelName());
        body.put("messages", List.of(Map.of("role", "system", "content", system), Map.of("role", "user", "content", user)));
        body.put("temperature", 0.2);
        body.put("stream", true);
        body.put("stream_options", Map.of("include_usage", true));
        HttpRequest req = request(p, "chat/completions", jsonBody(p.withExtras(body)), "application/json", timeout,
                "text/event-stream, application/json");
        try {
            HttpResponse<java.util.stream.Stream<String>> r = (p.external() ? external : internal).send(req,
                    HttpResponse.BodyHandlers.ofLines());
            check(r);
            String type = r.headers().firstValue("Content-Type").orElse("");
            if (!type.startsWith("text/event-stream")) {
                String all = String.join("\n", (Iterable<String>) r.body()::iterator);
                JsonNode content = json.readTree(all).path("choices").path(0).path("message").path("content");
                if (!content.isTextual()) {
                    throw ModelCallException.provider("BAD_RESPONSE", "chat response without content");
                }
                onDelta.accept(content.asText());
                return new Chat(content.asText(), json.readTree(all).path("usage").path("total_tokens").asLong(0));
            }
            StringBuilder text = new StringBuilder();
            long tokens = 0;
            for (java.util.Iterator<String> it = r.body().iterator(); it.hasNext(); ) {
                String line = it.next();
                if (!line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring(5).strip();
                if ("[DONE]".equals(data)) {
                    break;
                }
                JsonNode n = json.readTree(data);
                JsonNode delta = n.path("choices").path(0).path("delta").path("content");
                if (delta.isTextual() && !delta.asText().isEmpty()) {
                    text.append(delta.asText());
                    onDelta.accept(delta.asText());
                }
                if (n.path("usage").path("total_tokens").isNumber()) {
                    tokens = n.path("usage").path("total_tokens").asLong();
                }
            }
            return new Chat(text.toString(), tokens);
        } catch (HttpTimeoutException e) {
            throw ModelCallException.provider("TIMEOUT", "provider timed out");
        } catch (IOException | java.io.UncheckedIOException e) {
            throw ModelCallException.provider("IO", e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ModelCallException.provider("INTERRUPTED", "interrupted");
        }
    }

    private void check(HttpResponse<?> r) {
        if (r.statusCode() == 429) {
            throw ModelCallException.rateLimited("provider rate limited", retryAfter(r.headers().firstValue("Retry-After").orElse(null)));
        }
        if (r.statusCode() / 100 == 4) {
            String body = errorBody(r);
            String reason = contentRejection(body);
            if (reason != null) {
                throw ModelCallException.contentRejected("content rejected by provider (" + reason + ")");
            }
            // 转写服务（音频适配服务）不能猜语种：素材没有语种或语种不受支持。重试和换提供方都没用，等人指定语种
            String lang = languageError(body);
            if (lang != null) {
                throw new ModelCallException(lang, lang.equals(LANGUAGE_REQUIRED) ? "audio language is required"
                        : "audio language is not supported by the transcription provider", false, false);
            }
        }
        check(r.statusCode());
    }

    /** 错误响应体（只读前 8 KB，用于识别内容审核拒绝；不写日志）。 */
    @SuppressWarnings("unchecked")
    private static String errorBody(HttpResponse<?> r) {
        Object b = r.body();
        if (b instanceof byte[] bytes) {
            return new String(bytes, 0, Math.min(bytes.length, 8192), StandardCharsets.UTF_8);
        }
        if (b instanceof java.util.stream.Stream<?> lines) {
            try (java.util.stream.Stream<String> s = (java.util.stream.Stream<String>) lines) {
                return s.limit(200).collect(java.util.stream.Collectors.joining("\n"));
            }
        }
        return "";
    }

    /**
     * 内容审核拒绝的识别（16.9）：错误体中 {@code error.code}、{@code error.type} 或 {@code code} 命中配置的编码
     * （默认包含 OpenAI 的 content_filter、content_policy_violation，讯飞的 10013、10014、10019，阿里云的 data_inspection_failed，
     * 智谱的 1301）。@return 命中的编码；不是内容审核拒绝时为 null
     */
    public String contentRejection(String body) {
        if (body == null || body.isBlank() || contentRejectionCodes.isEmpty()) {
            return null;
        }
        try {
            JsonNode n = json.readTree(body);
            JsonNode e = n.path("error");
            for (JsonNode c : List.of(e.path("code"), e.path("type"), n.path("code"), n.path("error_code"))) {
                if ((c.isTextual() || c.isNumber()) && contentRejectionCodes.contains(c.asText())) {
                    return c.asText();
                }
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return null;
    }

    public static final String LANGUAGE_REQUIRED = "LANGUAGE_REQUIRED";
    public static final String LANGUAGE_UNSUPPORTED = "LANGUAGE_UNSUPPORTED";

    /** 错误体 {@code error.code} 为 language_required、unsupported_language 时返回对应的步骤错误码。 */
    String languageError(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            String c = json.readTree(body).path("error").path("code").asText("");
            return switch (c) {
                case "language_required" -> LANGUAGE_REQUIRED;
                case "unsupported_language" -> LANGUAGE_UNSUPPORTED;
                default -> null;
            };
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private java.util.Set<String> contentRejectionCodes = DEFAULT_CONTENT_REJECTION_CODES;

    public static final java.util.Set<String> DEFAULT_CONTENT_REJECTION_CODES = java.util.Set.of("content_filter",
            "content_policy_violation", "data_inspection_failed", "10013", "10014", "10019", "1301");

    /** 配置项 {@code model.content-rejection-codes}；为空时使用默认值。 */
    public void setContentRejectionCodes(java.util.Collection<String> codes) {
        this.contentRejectionCodes = codes == null || codes.isEmpty() ? DEFAULT_CONTENT_REJECTION_CODES : java.util.Set.copyOf(codes);
    }

    /** Retry-After：秒数或 HTTP 日期；无法解析时为空。 */
    public static Duration retryAfter(String v) {
        if (v == null || v.isBlank()) {
            return null;
        }
        try {
            long s = Long.parseLong(v.strip());
            return s < 0 ? null : Duration.ofSeconds(s);
        } catch (NumberFormatException e) {
            try {
                java.time.Instant at = java.time.ZonedDateTime.parse(v.strip(),
                        java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration d = Duration.between(java.time.Instant.now(), at);
                return d.isNegative() ? Duration.ZERO : d;
            } catch (java.time.format.DateTimeParseException ex) {
                return null;
            }
        }
    }

    private static void check(int s) {
        // 请求本身被拒绝：换提供方可能有用（不同模型的限制不同），但不计入熔断
        if (s == 400 || s == 413 || s == 422) {
            throw new ModelCallException("REJECTED_" + s, "provider rejected request", true, false);
        }
        if (s / 100 != 2) {
            throw ModelCallException.provider("HTTP_" + s, "provider returned " + s);
        }
    }

    private JsonNode post(Provider p, String path, byte[] body, String contentType, Duration timeout) {
        HttpRequest req = request(p, path, body, contentType, timeout, "application/json");
        try {
            HttpResponse<byte[]> r = (p.external() ? external : internal).send(req, HttpResponse.BodyHandlers.ofByteArray());
            check(r);
            return json.readTree(r.body());
        } catch (HttpTimeoutException e) {
            throw ModelCallException.provider("TIMEOUT", "provider timed out");
        } catch (IOException e) {
            throw ModelCallException.provider("IO", e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw ModelCallException.provider("INTERRUPTED", "interrupted");
        }
    }

    private HttpRequest request(Provider p, String path, byte[] body, String contentType, Duration timeout, String accept) {
        String base = p.endpoint().endsWith("/") ? p.endpoint() : p.endpoint() + "/";
        HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(base).resolve(path)).timeout(timeout)
                .header("Content-Type", contentType).header("Accept", accept)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (p.credentialRef() != null) {
            String key;
            try {
                key = credentials.read(p.credentialRef()).orElseThrow();
            } catch (RuntimeException e) {
                throw new ModelCallException("CREDENTIAL", "credential " + p.credentialRef() + " unavailable", true, true);
            }
            if (key != null) {
                rb.header("Authorization", "Bearer " + key);
            }
        }
        return rb.build();
    }
}
