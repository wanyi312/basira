package com.basira.data.projection;

import com.basira.data.support.Sql;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Elasticsearch 检索索引 {@code <前缀>-segments}：每个素材一条标题文档，加上每个当前有效的转写/正文段一条文档。
 * <ul>
 *   <li>文本字段有标准分词（中文按字切分）和阿拉伯语、英语、俄语分析器的子字段，查询时同时匹配。</li>
 *   <li>每条文档带 {@code org_id}，查询时只匹配本组织和 PUBLIC；命中的素材再从 PostgreSQL 读取（行级安全仍然生效）。</li>
 *   <li>素材重新处理（新任务取代旧任务）后按素材整体删除再写入。</li>
 * </ul>
 */
public class EsIndex {

    private final HttpJson http;
    private final JdbcTemplate jdbc;
    private final String index;
    private volatile boolean ensured;

    public EsIndex(HttpJson http, JdbcTemplate jdbc, String prefix) {
        this.http = http;
        this.jdbc = jdbc;
        this.index = prefix + "-segments";
    }

    public String index() {
        return index;
    }

    /** 索引不存在时按映射创建（多实例同时创建时，后到的收到 400 resource_already_exists，忽略）。 */
    public void ensureIndex() {
        if (ensured) {
            return;
        }
        try {
            http.send("HEAD", "/" + index, null);
        } catch (HttpJson.Failure e) {
            if (e.status() != 404) {
                throw e;
            }
            try {
                http.send("PUT", "/" + index, mapping());
            } catch (HttpJson.Failure f) {
                if (f.status() != 400 || !f.getMessage().contains("resource_already_exists")) {
                    throw f;
                }
            }
        }
        ensured = true;
    }

    static Map<String, Object> mapping() {
        Map<String, Object> multi = Map.of("type", "text", "analyzer", "standard", "fields", Map.of(
                "ar", Map.of("type", "text", "analyzer", "arabic"),
                "en", Map.of("type", "text", "analyzer", "english"),
                "ru", Map.of("type", "text", "analyzer", "russian")));
        Map<String, Object> props = new LinkedHashMap<>();
        for (String k : List.of("org_id", "asset_id", "segment_id", "source_type", "source_id", "language", "classification", "kind")) {
            props.put(k, Map.of("type", "keyword"));
        }
        props.put("seq", Map.of("type", "integer"));
        props.put("captured_at", Map.of("type", "date"));
        props.put("title", multi);
        props.put("text", multi);
        props.put("translation", multi);
        props.put("location", Map.of("type", "geo_point"));
        return Map.of("settings", Map.of("number_of_shards", 1), "mappings", Map.of("dynamic", "strict", "properties", props));
    }

    /**
     * 重新写入一个素材（在素材所属组织的上下文中调用）。素材不存在或不可检索（上传中、已拒收等）时只删除。
     *
     * @return 写入的文档数
     */
    /** 删除某个组织的全部检索投影（组织归档）。 */
    public void deleteOrg(String orgId) {
        ensureIndex();
        http.send("POST", "/" + index + "/_delete_by_query?refresh=true&conflicts=proceed",
                Map.of("query", Map.of("term", Map.of("org_id", orgId))));
    }

    public int reindexAsset(String assetId) {
        ensureIndex();
        http.send("POST", "/" + index + "/_delete_by_query?refresh=true&conflicts=proceed",
                Map.of("query", Map.of("term", Map.of("asset_id", assetId))));
        List<Map<String, Object>> assets = jdbc.queryForList("""
                SELECT id, org_id, source_type, source_id, title, language, classification, captured_at, lat, lng FROM da_asset
                WHERE id = ? AND status IN ('STORED', 'PROCESSING', 'PROCESSED', 'FAILED')""", assetId);
        if (assets.isEmpty()) {
            return 0;
        }
        Map<String, Object> a = assets.get(0);
        List<Map<String, Object>> docs = new ArrayList<>();
        Map<String, Object> head = base(a);
        head.put("kind", "asset");
        head.put("segment_id", "asset:" + assetId);
        head.put("title", a.get("title"));
        docs.add(head);
        jdbc.query("""
                SELECT id, seq, text, language, translation, translations FROM da_segment
                WHERE asset_id = ? AND superseded_by IS NULL ORDER BY seq""", rs -> {
            Map<String, Object> d = base(a);
            d.put("kind", "segment");
            d.put("segment_id", rs.getString("id"));
            d.put("seq", rs.getInt("seq"));
            d.put("text", rs.getString("text"));
            // 各语言译文都进索引（数组），用任一语言的译文都能检索到
            Map<String, Object> trs = Sql.map(rs, "translations");
            if (trs != null && !trs.isEmpty()) {
                d.put("translation", new ArrayList<>(trs.values()));
            } else {
                d.put("translation", rs.getString("translation"));
            }
            if (rs.getString("language") != null) {
                d.put("language", rs.getString("language"));
            }
            docs.add(d);
        }, assetId);
        StringBuilder bulk = new StringBuilder();
        ObjectMapper json = http.json();
        try {
            for (Map<String, Object> d : docs) {
                bulk.append(json.writeValueAsString(Map.of("index", Map.of("_index", index, "_id", d.get("segment_id"))))).append('\n');
                bulk.append(json.writeValueAsString(d)).append('\n');
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        JsonNode r = http.send("POST", "/_bulk?refresh=wait_for", bulk.toString(), "application/x-ndjson");
        if (r.path("errors").asBoolean(false)) {
            throw new IllegalStateException("Bulk indexing reported errors for asset " + assetId);
        }
        return docs.size();
    }

    private static Map<String, Object> base(Map<String, Object> a) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("org_id", a.get("org_id"));
        d.put("asset_id", a.get("id"));
        d.put("source_type", a.get("source_type"));
        d.put("source_id", a.get("source_id"));
        d.put("language", a.get("language"));
        d.put("classification", a.get("classification"));
        Object at = a.get("captured_at");
        d.put("captured_at", at instanceof java.sql.Timestamp t ? t.toInstant().toString() : String.valueOf(at));
        if (a.get("lat") != null && a.get("lng") != null) {
            d.put("location", Map.of("lat", a.get("lat"), "lon", a.get("lng")));
        }
        return d;
    }

    /**
     * 一条命中：素材 ID、得分、命中的段落片段（已去掉高亮标记以外的 HTML）、命中的段 ID（命中标题时为空）、
     * 片段所在的字段（text、translation 或 title）。
     */
    public record Hit(String assetId, double score, String snippet, String segmentId, String field) {
        public Hit(String assetId, double score, String snippet) {
            this(assetId, score, snippet, null, null);
        }
    }

    /**
     * 关键词检索，按素材合并（每个素材取得分最高的一条）。
     *
     * @param orgs 可见的组织（本组织和 PUBLIC）
     */
    public List<Hit> search(String q, List<String> orgs, Map<String, Object> in, int limit) {
        ensureIndex();
        List<Object> filters = new ArrayList<>();
        filters.add(Map.of("terms", Map.of("org_id", orgs)));
        if (in.get("source_types") instanceof List<?> types && !types.isEmpty()) {
            filters.add(Map.of("terms", Map.of("source_type", types)));
        }
        if (in.get("source_id") != null) {
            filters.add(Map.of("term", Map.of("source_id", in.get("source_id").toString())));
        }
        if (in.get("language") != null) {
            filters.add(Map.of("term", Map.of("language", in.get("language").toString())));
        }
        Map<String, Object> range = new LinkedHashMap<>();
        if (in.get("from") != null) {
            range.put("gte", Instant.parse(in.get("from").toString()).toString());
        }
        if (in.get("to") != null) {
            range.put("lte", Instant.parse(in.get("to").toString()).toString());
        }
        if (!range.isEmpty()) {
            filters.add(Map.of("range", Map.of("captured_at", range)));
        }
        if (in.get("bbox") instanceof List<?> bbox && bbox.size() == 4) {
            filters.add(Map.of("geo_bounding_box", Map.of("location", Map.of(
                    "top_left", Map.of("lat", bbox.get(3), "lon", bbox.get(0)),
                    "bottom_right", Map.of("lat", bbox.get(1), "lon", bbox.get(2))))));
        }
        Map<String, Object> must = Map.of("multi_match", Map.of("query", q, "type", "best_fields",
                "fields", List.of("title^2", "title.ar^2", "title.en^2", "title.ru^2", "text", "text.ar", "text.en", "text.ru",
                        "translation", "translation.ar", "translation.en", "translation.ru")));
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", limit);
        body.put("query", Map.of("bool", Map.of("must", List.of(must), "filter", filters)));
        body.put("collapse", Map.of("field", "asset_id"));
        body.put("_source", List.of("asset_id", "segment_id", "kind"));
        body.put("highlight", Map.of("fields", Map.of("text", Map.of(), "translation", Map.of(), "title", Map.of()),
                "fragment_size", 160, "number_of_fragments", 1, "pre_tags", List.of("<em>"), "post_tags", List.of("</em>"),
                "encoder", "html"));
        JsonNode r = http.send("POST", "/" + index + "/_search", body);
        List<Hit> hits = new ArrayList<>();
        for (JsonNode h : r.path("hits").path("hits")) {
            String snippet = null;
            String field = null;
            for (String f : List.of("text", "translation", "title")) {
                JsonNode frag = h.path("highlight").path(f);
                if (frag.isArray() && !frag.isEmpty()) {
                    snippet = frag.get(0).asText();
                    field = f;
                    break;
                }
            }
            JsonNode src = h.path("_source");
            String seg = "segment".equals(src.path("kind").asText()) ? src.path("segment_id").asText(null) : null;
            hits.add(new Hit(src.path("asset_id").asText(), h.path("_score").asDouble(), snippet, seg, field));
        }
        return hits;
    }

    /** 测试与运维：索引中的文档数。 */
    public long count() {
        return http.send("GET", "/" + index + "/_count", null).path("count").asLong();
    }
}
