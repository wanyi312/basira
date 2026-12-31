package com.basira.data.search;

import com.basira.data.config.DataProperties;
import com.basira.data.domain.DataErrors;
import com.basira.data.support.Guard;
import com.basira.data.support.Sql;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * {@code POST /search} 的过渡实现：在 PostgreSQL 中按子串匹配素材标题和转写/翻译段（不分词，中文、阿拉伯文都可用），
 * 可按素材类型、信源、时间、语言、地理范围过滤。Elasticsearch 投影实现后改为全文检索，接口不变。
 */
public class SearchService {

    private final JdbcTemplate jdbc;
    private final DataProperties.Query cfg;
    private com.basira.data.projection.EsIndex es;

    /** 部署了 Elasticsearch 时（{@code data.search.engine=elasticsearch}）改用全文检索。 */
    public void setEs(com.basira.data.projection.EsIndex es) {
        this.es = es;
    }

    public SearchService(JdbcTemplate jdbc, DataProperties props) {
        this.jdbc = jdbc;
        this.cfg = props.getQuery();
        this.postgis = props.getExt().isPostgis();
    }

    private final boolean postgis;

    private ModelClient model;
    private boolean pgvector;
    private org.springframework.transaction.support.TransactionTemplate tx;

    /** 语义检索：模型引擎生成查询向量，pgvector 近邻查询（{@code data.ext.pgvector=true} 时）。 */
    public void setSemantic(ModelClient model, boolean pgvector, org.springframework.transaction.PlatformTransactionManager tm) {
        this.model = model;
        this.pgvector = pgvector;
        this.tx = new org.springframework.transaction.support.TransactionTemplate(tm);
        this.tx.setReadOnly(true);
    }

    /** RRF 融合常数（Reciprocal Rank Fusion）。 */
    static final int RRF_K = 60;

    /**
     * {@code POST /search}。{@code mode}：{@code keyword}（默认）、{@code semantic}（语义近邻）、{@code hybrid}（两者按 RRF 融合）。
     * 模型调用在数据库事务之外进行，不占用连接。
     */
    public Map<String, Object> search(Map<String, Object> in) {
        Guard.dataOrg();
        String q = in.get("q") == null ? null : in.get("q").toString().strip();
        if (q == null || q.length() < 2 || q.length() > 200) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.search.q"));
        }
        int limit = in.get("limit") instanceof Number n ? Math.min(Math.max(1, n.intValue()), cfg.getMaxPageSize()) : 50;
        String mode = in.get("mode") == null ? "keyword" : in.get("mode").toString();
        if (!List.of("keyword", "semantic", "hybrid").contains(mode)) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "mode"));
        }
        if ("keyword".equals(mode)) {
            return inTx(() -> keyword(q, in, limit));
        }
        if (model == null || !pgvector) {
            throw new BasiraException(DataErrors.SEMANTIC_UNAVAILABLE);
        }
        float[] vector;
        try {
            vector = model.embed(q);
        } catch (ModelClient.ModelUnavailable e) {
            throw new BasiraException(DataErrors.SEMANTIC_UNAVAILABLE);
        }
        if ("semantic".equals(mode)) {
            return inTx(() -> semantic(vector, in, limit));
        }
        return inTx(() -> fuse(keyword(q, in, limit), semantic(vector, in, limit), limit));
    }

    private Map<String, Object> inTx(java.util.function.Supplier<Map<String, Object>> action) {
        if (tx == null) {
            throw new IllegalStateException("SearchService transaction manager not set");
        }
        return tx.execute(st -> action.get());
    }

    /** 语义近邻：查询向量与转写段向量的余弦距离，按素材合并（取最接近的段）。 */
    private Map<String, Object> semantic(float[] vector, Map<String, Object> in, int limit) {
        StringBuilder v = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            v.append(i == 0 ? "" : ",").append(vector[i]);
        }
        String vec = v.append(']').toString();
        List<Object> args = new ArrayList<>();
        StringBuilder where = new StringBuilder();
        filters(in, where, args);
        Sql.timeout(jdbc, cfg.getStatementTimeoutMs());
        try {
            List<Object> all = new ArrayList<>();
            all.add(vec);
            all.add(vec);
            all.add(Math.max(limit * 5, 100));
            all.addAll(args);
            all.add(limit + 1);
            List<Map<String, Object>> rows = jdbc.query(semanticSql(where.toString()), (rs, i) -> {
                Map<String, Object> m = row(rs);
                String hit = rs.getString("hit");
                m.put("snippet", hit == null ? null : hit.length() > 160 ? hit.substring(0, 160) + "…" : hit);
                m.put("segment_id", rs.getString("hit_id"));
                m.put("score", 1 - rs.getDouble("dist"));
                return m;
            }, all.subList(0, all.size() - 1).toArray());
            rows.sort((x, y) -> Double.compare((double) y.get("score"), (double) x.get("score")));
            boolean more = rows.size() > limit;
            List<Map<String, Object>> page = more ? new ArrayList<>(rows.subList(0, limit)) : rows;
            withTranslations(page, null);
            return Map.of("items", page, "has_more", more);
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        }
    }

    /** 语义近邻检索语句；{@code where} 为 {@link #filters} 生成的 “ AND …” 条件。 */
    static String semanticSql(String where) {
        return """
                WITH near AS (
                  SELECT e.owner_id, e.vec <=> ?::vector AS dist FROM da_embedding e
                  WHERE e.owner_type = 'segment' AND e.vec IS NOT NULL ORDER BY e.vec <=> ?::vector LIMIT ?)
                SELECT DISTINCT ON (a.id) a.id, a.org_id, a.source_type, a.source_id, a.title, a.language, a.captured_at,
                       a.classification, s.id AS hit_id, s.text AS hit, n.dist
                FROM near n JOIN da_segment s ON s.id = n.owner_id AND s.superseded_by IS NULL
                JOIN da_asset a ON a.id = s.asset_id
                WHERE a.status IN ('STORED', 'PROCESSING', 'PROCESSED', 'FAILED')""" + where + "\nORDER BY a.id, n.dist";
    }

    /** 两组结果按 RRF 融合：每个素材得分 = Σ 1 / (60 + 名次)。 */
    @SuppressWarnings("unchecked")
    static Map<String, Object> fuse(Map<String, Object> keyword, Map<String, Object> semantic, int limit) {
        Map<String, Map<String, Object>> items = new LinkedHashMap<>();
        Map<String, Double> score = new LinkedHashMap<>();
        for (Map<String, Object> list : List.of(keyword, semantic)) {
            List<Map<String, Object>> rows = (List<Map<String, Object>>) list.get("items");
            for (int i = 0; i < rows.size(); i++) {
                String id = (String) rows.get(i).get("asset_id");
                items.putIfAbsent(id, new LinkedHashMap<>(rows.get(i)));
                score.merge(id, 1.0 / (RRF_K + i + 1), Double::sum);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(items.values());
        for (Map<String, Object> m : out) {
            m.put("score", score.get((String) m.get("asset_id")));
        }
        out.sort((x, y) -> Double.compare((double) y.get("score"), (double) x.get("score")));
        boolean more = out.size() > limit || Boolean.TRUE.equals(keyword.get("has_more")) || Boolean.TRUE.equals(semantic.get("has_more"));
        return Map.of("items", out.size() > limit ? out.subList(0, limit) : out, "has_more", more);
    }

    private static Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("asset_id", rs.getString("id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("source_type", rs.getString("source_type"));
        m.put("source_id", rs.getString("source_id"));
        m.put("title", rs.getString("title"));
        m.put("language", rs.getString("language"));
        m.put("captured_at", Sql.iso(rs, "captured_at"));
        m.put("classification", rs.getString("classification"));
        return m;
    }

    /** 素材的过滤条件（来源类型、来源、语言、时间、地理范围），以 AND 追加到 {@code where}。 */
    private void filters(Map<String, Object> in, StringBuilder where, List<Object> args) {
        if (in.get("source_types") instanceof List<?> types && !types.isEmpty()) {
            where.append(" AND a.source_type = ANY (?)");
            args.add(types.stream().map(String::valueOf).toArray(String[]::new));
        }
        if (in.get("source_id") != null) {
            where.append(" AND a.source_id = ?");
            args.add(in.get("source_id").toString());
        }
        if (in.get("language") != null) {
            where.append(" AND a.language = ?");
            args.add(in.get("language").toString());
        }
        if (in.get("from") != null) {
            where.append(" AND a.captured_at >= ?");
            args.add(Sql.ts(Instant.parse(in.get("from").toString())));
        }
        if (in.get("to") != null) {
            where.append(" AND a.captured_at <= ?");
            args.add(Sql.ts(Instant.parse(in.get("to").toString())));
        }
        if (in.get("bbox") instanceof List<?> bbox) {
            if (bbox.size() != 4 || bbox.stream().anyMatch(x -> !(x instanceof Number))) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "bbox"));
            }
            double[] b = bbox.stream().mapToDouble(x -> ((Number) x).doubleValue()).toArray();
            if (!com.basira.data.support.Geo.valid(b[0], b[1], b[2], b[3])) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "bbox"));
            }
            where.append(" AND ").append(com.basira.data.support.Geo.bbox("a", postgis, b[0], b[1], b[2], b[3], args));
        }
    }

    private Map<String, Object> keyword(String q, Map<String, Object> in, int limit) {
        if (es != null) {
            return searchEs(q, in, limit);
        }
        String like = "%" + Sql.likeEscape(q) + "%";
        StringBuilder where = new StringBuilder(" WHERE a.status IN ('STORED', 'PROCESSING', 'PROCESSED', 'FAILED')");
        List<Object> args = new ArrayList<>();
        filters(in, where, args);
        String sql = """
                SELECT a.id, a.org_id, a.source_type, a.source_id, a.title, a.language, a.captured_at, a.classification,
                       h.id AS hit_id, h.text AS hit
                FROM da_asset a
                LEFT JOIN LATERAL (SELECT s.id, s.text FROM da_segment s WHERE s.asset_id = a.id AND s.superseded_by IS NULL
                          AND (s.text ILIKE ? OR EXISTS (SELECT 1 FROM jsonb_each_text(s.translations) e WHERE e.value ILIKE ?))
                          ORDER BY s.seq LIMIT 1) h ON true""" + where + """
                 AND (a.title ILIKE ? OR EXISTS (SELECT 1 FROM da_segment s WHERE s.asset_id = a.id AND s.superseded_by IS NULL
                          AND (s.text ILIKE ? OR EXISTS (SELECT 1 FROM jsonb_each_text(s.translations) e WHERE e.value ILIKE ?))))
                ORDER BY a.captured_at DESC LIMIT ?""";
        List<Object> all = new ArrayList<>(List.of(like, like));
        all.addAll(args);
        all.addAll(List.of(like, like, like, limit + 1));
        Sql.timeout(jdbc, cfg.getStatementTimeoutMs());
        try {
            List<Map<String, Object>> rows = jdbc.query(sql, (rs, i) -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("asset_id", rs.getString("id"));
                m.put("org_id", rs.getString("org_id"));
                m.put("source_type", rs.getString("source_type"));
                m.put("source_id", rs.getString("source_id"));
                m.put("title", rs.getString("title"));
                m.put("language", rs.getString("language"));
                m.put("captured_at", Sql.iso(rs, "captured_at"));
                m.put("classification", rs.getString("classification"));
                m.put("snippet", snippet(rs.getString("hit"), q));
                m.put("segment_id", rs.getString("hit_id"));
                return m;
            }, all.toArray());
            boolean more = rows.size() > limit;
            List<Map<String, Object>> page = more ? new ArrayList<>(rows.subList(0, limit)) : rows;
            withTranslations(page, q);
            return Map.of("items", page, "has_more", more);
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        }
    }

    /**
     * Elasticsearch 全文检索：按得分排序、每个素材一条；命中的素材再从 PostgreSQL 读取（行级安全生效，索引中的过期数据不会泄露）。
     */
    private Map<String, Object> searchEs(String q, Map<String, Object> in, int limit) {
        if (in.get("bbox") instanceof List<?> bbox && (bbox.size() != 4 || bbox.stream().anyMatch(x -> !(x instanceof Number)))) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "bbox"));
        }
        for (String k : List.of("from", "to")) {
            if (in.get(k) != null) {
                Sql.instantOrNull(in.get(k));
            }
        }
        String org = com.basira.sdk.context.ContextHolder.require().orgId();
        List<String> orgs = com.basira.sdk.context.Orgs.PUBLIC.equals(org) ? List.of(org) : List.of(org, com.basira.sdk.context.Orgs.PUBLIC);
        List<com.basira.data.projection.EsIndex.Hit> hits = es.search(q, orgs, in, limit + 1);
        if (hits.isEmpty()) {
            return Map.of("items", List.of(), "has_more", false);
        }
        Map<String, Map<String, Object>> byId = new LinkedHashMap<>();
        jdbc.query("""
                SELECT id, org_id, source_type, source_id, title, language, captured_at, classification FROM da_asset
                WHERE id = ANY (?) AND status IN ('STORED', 'PROCESSING', 'PROCESSED', 'FAILED')""", rs -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("asset_id", rs.getString("id"));
            m.put("org_id", rs.getString("org_id"));
            m.put("source_type", rs.getString("source_type"));
            m.put("source_id", rs.getString("source_id"));
            m.put("title", rs.getString("title"));
            m.put("language", rs.getString("language"));
            m.put("captured_at", Sql.iso(rs, "captured_at"));
            m.put("classification", rs.getString("classification"));
            byId.put(rs.getString("id"), m);
        }, (Object) hits.stream().map(com.basira.data.projection.EsIndex.Hit::assetId).toArray(String[]::new));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (com.basira.data.projection.EsIndex.Hit h : hits) {
            Map<String, Object> m = byId.get(h.assetId());
            if (m != null) {
                m.put("snippet", plain(h.snippet()));
                if (h.segmentId() != null) {
                    m.put("segment_id", h.segmentId());
                }
                if ("translation".equals(h.field())) {
                    // 片段来自译文：摘要改用原文，译文由 withTranslations 补上
                    m.put("snippet_from_translation", true);
                }
                m.put("score", h.score());
                rows.add(m);
            }
        }
        boolean more = rows.size() > limit;
        List<Map<String, Object>> page = more ? new ArrayList<>(rows.subList(0, limit)) : rows;
        withTranslations(page, q);
        return Map.of("items", page, "has_more", more);
    }

    /**
     * 给检索结果补上标题的多语言译文 {@code title_translations}（与标题相同的那一段的译文，{语言: 译文}），
     * 前端在原文语种与界面语言不同时显示对应语言的译文标题。用译文中的词命中时，摘要换回原文。
     * 在检索的事务中执行，行级安全生效。
     */
    private void withTranslations(List<Map<String, Object>> rows, String q) {
        if (rows.isEmpty()) {
            return;
        }
        String[] assets = rows.stream().map(r -> (String) r.get("asset_id")).toArray(String[]::new);
        Map<String, Map<String, Object>> titles = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (s.asset_id) s.asset_id, s.translations
                FROM da_segment s JOIN da_asset a ON a.id = s.asset_id
                WHERE s.asset_id = ANY (?) AND s.superseded_by IS NULL AND s.translations IS NOT NULL
                  AND btrim(s.text) = btrim(a.title)
                ORDER BY s.asset_id, s.seq""", rs -> {
            titles.put(rs.getString("asset_id"), Sql.map(rs, "translations"));
        }, (Object) assets);
        String[] fromTranslation = rows.stream().filter(r -> Boolean.TRUE.equals(r.get("snippet_from_translation")))
                .map(r -> r.get("segment_id")).filter(String.class::isInstance).toArray(String[]::new);
        Map<String, String> texts = new HashMap<>();
        if (fromTranslation.length > 0) {
            jdbc.query("SELECT id, text FROM da_segment WHERE id = ANY (?)", rs -> {
                texts.put(rs.getString(1), rs.getString(2));
            }, (Object) fromTranslation);
        }
        for (Map<String, Object> r : rows) {
            Map<String, Object> t = titles.get((String) r.get("asset_id"));
            if (t != null) {
                r.put("title_translations", t);
            }
            if (Boolean.TRUE.equals(r.remove("snippet_from_translation")) && r.get("segment_id") instanceof String id
                    && texts.containsKey(id)) {
                r.put("snippet", excerpt(texts.get(id), null));
            }
        }
    }

    /** 片段：包含查询词时取它前后各 60 个字符，否则取开头 160 个字符。 */
    static String excerpt(String text, String q) {
        if (text == null) {
            return null;
        }
        if (q != null && !q.isBlank() && text.toLowerCase().contains(q.toLowerCase())) {
            return snippet(text, q);
        }
        return text.length() > 160 ? text.substring(0, 160) + "…" : text;
    }

    /** 高亮片段 → 纯文本（去掉标记，还原转义）。 */
    static String plain(String html) {
        if (html == null) {
            return null;
        }
        return html.replace("<em>", "").replace("</em>", "").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replace("&#x27;", "'").replace("&#39;", "'").replace("&#x2F;", "/").replace("&amp;", "&");
    }

    private static String snippet(String text, String q) {
        if (text == null) {
            return null;
        }
        int i = text.toLowerCase().indexOf(q.toLowerCase());
        int start = Math.max(0, i - 60);
        int end = Math.min(text.length(), (i < 0 ? 0 : i) + q.length() + 60);
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }
}
