package com.basira.biz.factcheck;

import com.basira.biz.client.UserForwarder;
import com.basira.biz.config.BizProperties;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 事实检测（doc/事实检测设计.md）：用同一事件的其他报道逐条核对文章的关键事实声明。
 * 读数据、调用模型都以用户本人的令牌转发（数据服务按用户权限检查，模型调用计入本组织配额）；结果按组织保存。
 */
public class FactCheckService {

    /** 下游返回错误：原样返回给工作台。 */
    public static final class Downstream extends RuntimeException {
        private final transient ResponseEntity<byte[]> response;

        public Downstream(ResponseEntity<byte[]> response) {
            super("downstream " + response.getStatusCode());
            this.response = response;
        }

        public ResponseEntity<byte[]> response() {
            return response;
        }
    }

    static final int MAX_SOURCES = 8;
    static final int CLAIM_CHARS = 6000;
    static final int SOURCE_CHARS = 3000;
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);
    private static final Duration MODEL_TIMEOUT = Duration.ofSeconds(80);

    private final UserForwarder forwarder;
    private final BizProperties props;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    public FactCheckService(UserForwarder forwarder, BizProperties props, JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.forwarder = forwarder;
        this.props = props;
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    /** 本组织最近一次的结果；没有时为 null。 */
    public Map<String, Object> latest(String assetId) {
        List<String> rows = jdbc.queryForList("""
                SELECT result::text FROM biz_fact_check WHERE org_id = current_setting('app.org_id', true) AND asset_id = ?
                ORDER BY checked_at DESC, id DESC LIMIT 1""", String.class, assetId);
        return rows.isEmpty() ? null : read(rows.get(0), new TypeReference<>() { });
    }

    public Map<String, Object> check(String assetId, String target) {
        String path = "/assets/" + enc(assetId);
        Map<String, Object> asset = data(path);
        String own = FactCheckScore.platform(asset);
        Map<String, Object> same = data(path + "/same-event");
        List<Map<String, Object>> reports = list(same.get("reports"));
        List<Map<String, Object>> picked = FactCheckScore.pick(reports, own, MAX_SOURCES);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("asset_id", assetId);
        out.put("platform_count", same.get("platform_count"));
        if (picked.isEmpty()) {
            // 没有其他报道：不调用模型，也不保存
            out.put("verdict", "unverified");
            out.put("reason", "no_reports");
            out.put("score", null);
            out.put("claims", List.of());
            out.put("sources", List.of());
            out.put("hours", same.get("hours"));
            return out;
        }
        Map<String, Object> claim = new LinkedHashMap<>();
        claim.put("title", asset.get("title"));
        claim.put("text", text(assetId, asset, CLAIM_CHARS));
        claim.put("outlet", own);
        claim.put("published_at", asset.get("captured_at"));
        List<Map<String, Object>> sources = new ArrayList<>();
        List<Map<String, Object>> refs = new ArrayList<>();
        Map<String, String> platformOf = new LinkedHashMap<>();
        Map<String, Map<String, Object>> byRef = new LinkedHashMap<>();
        int i = 1;
        for (Map<String, Object> r : picked) {
            String ref = "S" + i++;
            String id = (String) r.get("id");
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("ref", ref);
            s.put("outlet", FactCheckScore.platform(r));
            s.put("title", r.get("title"));
            s.put("published_at", r.get("captured_at"));
            s.put("text", text(id, r, SOURCE_CHARS));
            sources.add(s);
            platformOf.put(ref, FactCheckScore.platform(r));
            Map<String, Object> d = new LinkedHashMap<>();
            d.put("ref", ref);
            d.put("asset_id", id);
            d.put("title", r.get("title"));
            d.put("source_id", r.get("source_id"));
            d.put("source_type", r.get("source_type"));
            d.put("captured_at", r.get("captured_at"));
            d.put("same_platform", own.equals(FactCheckScore.platform(r)));
            refs.add(d);
            byRef.put(ref, d);
        }
        Map<String, Object> req = new LinkedHashMap<>();
        req.put("claim", claim);
        req.put("sources", sources);
        req.put("target", target == null || target.isBlank() ? "zh" : target);
        if (asset.get("classification") != null) {
            req.put("classification", asset.get("classification"));
        }
        Map<String, Object> model = map(call(props.getModelUri(), "POST", "/v1/fact-check", bytes(req), MODEL_TIMEOUT));
        List<FactCheckScore.Judged> judged = new ArrayList<>();
        for (Map<String, Object> c : list(model.get("claims"))) {
            judged.add(new FactCheckScore.Judged((String) c.get("claim"), strings(c.get("supported_by")), strings(c.get("contradicted_by")),
                    (String) c.get("note")));
        }
        FactCheckScore.Result res = FactCheckScore.score(judged, platformOf, own);
        Instant now = clock.instant();
        String id = Ids.next("FCK");
        out.put("id", id);
        out.put("verdict", res.verdict());
        out.put("score", res.score());
        out.put("claims", res.claims().stream().map(c -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("claim", c.claim());
            m.put("status", c.status());
            m.put("score", c.score());
            m.put("platforms", c.platforms());
            m.put("supported_by", c.supportedBy().stream().map(byRef::get).toList());
            m.put("contradicted_by", c.contradictedBy().stream().map(byRef::get).toList());
            m.put("note", c.note());
            return m;
        }).toList());
        out.put("sources", refs);
        out.put("checked_at", now.toString());
        out.put("checked_by", ContextHolder.require().actorId());
        out.put("model", model.get("model_name"));
        out.put("target", req.get("target"));
        jdbc.update("""
                INSERT INTO biz_fact_check (id, org_id, asset_id, verdict, score, result, checked_by, checked_at)
                VALUES (?, current_setting('app.org_id', true), ?, ?, ?, ?::jsonb, ?, ?)""",
                id, assetId, res.verdict(), res.score(), new String(bytes(out), StandardCharsets.UTF_8), out.get("checked_by"), Sql.ts(now));
        return out;
    }

    /** 标题加片段文本，截断到上限。 */
    private String text(String assetId, Map<String, Object> asset, int max) {
        StringBuilder b = new StringBuilder();
        for (Map<String, Object> s : listOf(call(props.getDataUri(), "GET", "/assets/" + enc(assetId) + "/segments", null, READ_TIMEOUT))) {
            if (b.length() >= max) {
                break;
            }
            Object t = s.get("text");
            if (t instanceof String x && !x.isBlank()) {
                b.append(x).append('\n');
            }
        }
        if (b.isEmpty() && asset.get("title") instanceof String t) {
            b.append(t);
        }
        return b.length() > max ? b.substring(0, max) : b.toString();
    }

    private Map<String, Object> data(String path) {
        return map(call(props.getDataUri(), "GET", path, null, READ_TIMEOUT));
    }

    private Object call(String base, String method, String path, byte[] body, Duration timeout) {
        ResponseEntity<byte[]> r = forwarder.forward(base, method, path, body, timeout);
        if (!r.getStatusCode().is2xxSuccessful()) {
            throw new Downstream(r);
        }
        Map<String, Object> env = read(new String(r.getBody(), StandardCharsets.UTF_8), new TypeReference<>() { });
        return env.get("data");
    }

    private byte[] bytes(Object o) {
        try {
            return json.writeValueAsBytes(o);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private <T> T read(String s, TypeReference<T> t) {
        try {
            return json.readValue(s, t);
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> list(Object o) {
        return o instanceof List<?> l ? l.stream().filter(Map.class::isInstance).map(x -> (Map<String, Object>) x).toList() : List.of();
    }

    /** segments 返回列表，或 {items: [...]}。 */
    private static List<Map<String, Object>> listOf(Object o) {
        return o instanceof Map<?, ?> m ? list(m.get("items")) : list(o);
    }

    private static List<String> strings(Object o) {
        return o instanceof List<?> l ? l.stream().filter(String.class::isInstance).map(String.class::cast).toList() : List.of();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
