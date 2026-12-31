package com.basira.source.adapter.ais;

import com.basira.source.adapter.AdapterMode;
import com.basira.source.adapter.Checkpoints;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.SourceContext;
import com.basira.source.adapter.StreamSession;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/**
 * 海上航迹：aisstream.io 实时推送（WebSocket，待确认清单第 58 项）。
 * <pre>
 * {"endpoint": "wss://stream.aisstream.io/v0/stream",            // 可选，默认值
 *  "message_types": ["PositionReport", "StandardClassBPositionReport", "ExtendedClassBPositionReport"],   // 可选
 *  "bounding_boxes": [[[24.0, 54.0], [27.0, 57.0]]],               // 可选；不填时按采集区域换算
 *  "mmsi": ["211234567"],                                          // 可选，只订阅这些船（最多 50 个）
 *  "stale_seconds": 300}                                           // 可选，没有消息多久后重连
 * </pre>
 * 密钥（API Key）放在信源的凭据引用中，连接后 3 秒内随订阅消息发送（aisstream 的要求）；订阅范围必须有，
 * 没有采集区域也没有 bounding_boxes 时拒绝连接（不订阅全球，数据量过大）。出口域名需登记 {@code stream.aisstream.io}。
 * 只处理带位置的报告；静态信息（ShipStaticData）中的船名在位置报告的 MetaData 中也有，暂不单独处理。
 */
@Component
public class AisStreamAdapter implements SourceAdapter {

    static final String DEFAULT_ENDPOINT = "wss://stream.aisstream.io/v0/stream";
    static final List<String> DEFAULT_TYPES = List.of("PositionReport", "StandardClassBPositionReport", "ExtendedClassBPositionReport");
    static final Set<String> POSITION_TYPES = Set.of("PositionReport", "StandardClassBPositionReport", "ExtendedClassBPositionReport",
            "LongRangeAisBroadcastMessage");
    static final Set<String> ALLOWED_TYPES = Set.of("PositionReport", "StandardClassBPositionReport", "ExtendedClassBPositionReport",
            "LongRangeAisBroadcastMessage", "ShipStaticData", "StaticDataReport");
    private static final ObjectMapper JSON = new ObjectMapper();
    /** MetaData.time_utc，如 "2022-12-29 18:22:32.318353 +0000 UTC" */
    private static final DateTimeFormatter TIME = new DateTimeFormatterBuilder().appendPattern("yyyy-MM-dd HH:mm:ss")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd().toFormatter();

    @Override
    public String name() {
        return "aisstream";
    }

    @Override
    public String type() {
        return "ais";
    }

    @Override
    public AdapterMode mode() {
        return AdapterMode.STREAM;
    }

    @Override
    public List<String> validateConfig(JsonNode config) {
        List<String> errors = new ArrayList<>();
        String ep = config.path("endpoint").asText(DEFAULT_ENDPOINT);
        if (!ep.startsWith("wss://") && !ep.startsWith("ws://")) {
            errors.add("endpoint");
        }
        for (JsonNode t : config.path("message_types")) {
            if (!ALLOWED_TYPES.contains(t.asText())) {
                errors.add("message_types");
            }
        }
        JsonNode boxes = config.path("bounding_boxes");
        if (!boxes.isMissingNode()) {
            if (!boxes.isArray()) {
                errors.add("bounding_boxes");
            }
            for (JsonNode b : boxes) {
                if (!b.isArray() || b.size() != 2 || !corner(b.get(0)) || !corner(b.get(1))) {
                    errors.add("bounding_boxes");
                }
            }
        }
        JsonNode mmsi = config.path("mmsi");
        if (!mmsi.isMissingNode()) {
            if (!mmsi.isArray() || mmsi.size() > 50) {
                errors.add("mmsi");
            }
            for (JsonNode m : mmsi) {
                if (!Ais.validMmsi(m.asText())) {
                    errors.add("mmsi");
                }
            }
        }
        return errors.stream().distinct().toList();
    }

    private static boolean corner(JsonNode c) {
        return c != null && c.isArray() && c.size() == 2 && c.get(0).isNumber() && c.get(1).isNumber()
                && Math.abs(c.get(0).asDouble()) <= 90 && Math.abs(c.get(1).asDouble()) <= 180;
    }

    /** 订阅消息（含密钥，不写日志）。 */
    ObjectNode subscription(SourceContext ctx) {
        String key = ctx.credential().filter(k -> !k.isBlank())
                .orElseThrow(() -> new IllegalStateException("aisstream API key is not configured (credential_ref)"));
        ObjectNode sub = JSON.createObjectNode();
        sub.put("APIKey", key.strip());
        ArrayNode boxes = sub.putArray("BoundingBoxes");
        JsonNode configured = ctx.config().path("bounding_boxes");
        if (configured.isArray() && !configured.isEmpty()) {
            configured.forEach(boxes::add);
        } else {
            for (Ais.Box b : Ais.boxes(ctx.areas())) {
                ArrayNode box = boxes.addArray();
                box.addArray().add(b.south()).add(b.west());
                box.addArray().add(b.north()).add(b.east());
            }
        }
        if (boxes.isEmpty()) {
            throw new IllegalStateException("No collection area or bounding_boxes configured for this AIS stream");
        }
        ArrayNode types = sub.putArray("FilterMessageTypes");
        JsonNode t = ctx.config().path("message_types");
        if (t.isArray() && !t.isEmpty()) {
            t.forEach(types::add);
        } else {
            DEFAULT_TYPES.forEach(types::add);
        }
        JsonNode mmsi = ctx.config().path("mmsi");
        if (mmsi.isArray() && !mmsi.isEmpty()) {
            ArrayNode m = sub.putArray("FiltersShipMMSI");
            mmsi.forEach(x -> m.add(x.asText()));
        }
        return sub;
    }

    @Override
    public StreamSession open(SourceContext ctx, Checkpoints checkpoint, Consumer<RawRecord> sink) throws Exception {
        ObjectNode sub = subscription(ctx);
        URI uri = URI.create(ctx.config().path("endpoint").asText(DEFAULT_ENDPOINT));
        EgressHttp.WebSocketHandle ws = ctx.http().openWebSocket(uri, Map.of(), text -> {
            JsonNode msg;
            try {
                msg = JSON.readTree(text);
            } catch (Exception e) {
                msg = JSON.createObjectNode().put("_unparsable", text.length() > 200 ? text.substring(0, 200) : text);
            }
            sink.accept(new RawRecord("-", msg, ctx.clock().instant()));
        });
        try {
            ws.send(JSON.writeValueAsString(sub));
        } catch (RuntimeException e) {
            ws.close();
            throw e;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("endpoint", uri.getHost());
        detail.put("bounding_boxes", sub.path("BoundingBoxes").size());
        detail.put("message_types", JSON.convertValue(sub.path("FilterMessageTypes"), List.class));
        return new StreamSession() {
            @Override
            public CompletableFuture<Void> closed() {
                return ws.closed();
            }

            @Override
            public Map<String, Object> detail() {
                return detail;
            }

            @Override
            public void close() {
                ws.close();
            }
        };
    }

    @Override
    public List<Normalized> normalize(SourceContext ctx, RawRecord raw) {
        JsonNode m = raw.payload();
        if (m.has("error")) {
            // aisstream 以消息形式报告错误（如密钥无效），之后关闭连接
            throw new IllegalArgumentException("aisstream error: " + m.path("error").asText());
        }
        String type = m.path("MessageType").asText("");
        if (!POSITION_TYPES.contains(type)) {
            if (ALLOWED_TYPES.contains(type)) {
                return List.of(); // 静态信息：不产生航迹点
            }
            throw new IllegalArgumentException("Unknown AIS message type " + type);
        }
        JsonNode meta = m.path("MetaData");
        JsonNode body = m.path("Message").path(type);
        String mmsi = meta.path("MMSI").asText(body.path("UserID").asText(""));
        if (!Ais.validMmsi(mmsi) || (body.has("Valid") && !body.path("Valid").asBoolean(true))) {
            throw new IllegalArgumentException("invalid report");
        }
        double lat = body.has("Latitude") ? body.path("Latitude").asDouble() : meta.path("latitude").asDouble(91);
        double lng = body.has("Longitude") ? body.path("Longitude").asDouble() : meta.path("longitude").asDouble(181);
        if (!Ais.validPosition(lat, lng)) {
            throw new IllegalArgumentException("position not available");
        }
        Instant ts = time(meta.path("time_utc").asText(null), raw.fetchedAt());
        Double sog = body.has("Sog") ? body.path("Sog").asDouble() : null;
        Double hdg = Ais.heading(body.has("TrueHeading") ? body.path("TrueHeading").asDouble() : null,
                body.has("Cog") ? body.path("Cog").asDouble() : null);
        Integer accuracy = body.has("PositionAccuracy") ? (body.path("PositionAccuracy").asBoolean() ? 1 : 0) : null;
        String name = meta.path("ShipName").asText(body.path("Name").asText(null));
        return List.of(Ais.point(mmsi, ts, lat, lng, sog, hdg, name, accuracy, ctx.sourceId()));
    }

    static Instant time(String s, Instant fallback) {
        if (s == null || s.isBlank()) {
            return fallback;
        }
        try {
            String t = s.strip();
            int plus = t.indexOf(" +");
            if (plus > 0) {
                t = t.substring(0, plus);
            }
            return LocalDateTime.parse(t, TIME).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    /** 建立连接、发送订阅，等第一条消息或错误（最长 10 秒）后断开。 */
    @Override
    public HealthProbe probe(SourceContext ctx) {
        long start = System.nanoTime();
        CompletableFuture<JsonNode> first = new CompletableFuture<>();
        try (StreamSession s = open(ctx, new Checkpoints(Map.of()), r -> first.complete(r.payload()))) {
            JsonNode msg = first.applyToEither(s.closed().thenApply(v -> (JsonNode) null), x -> x).get(10, TimeUnit.SECONDS);
            long ms = (System.nanoTime() - start) / 1_000_000;
            if (msg == null) {
                return new HealthProbe(false, ms, null, "Closed without data", Map.of());
            }
            if (msg.has("error")) {
                return new HealthProbe(false, ms, null, msg.path("error").asText(), Map.of());
            }
            return new HealthProbe(true, ms, 101, null, Map.of("first_message_type", msg.path("MessageType").asText("")));
        } catch (Exception e) {
            Throwable c = e instanceof java.util.concurrent.ExecutionException && e.getCause() != null ? e.getCause() : e;
            return new HealthProbe(false, (System.nanoTime() - start) / 1_000_000, null,
                    c.getClass().getSimpleName() + ": " + c.getMessage(), Map.of());
        }
    }
}
