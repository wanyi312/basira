package com.basira.data.kb;

import com.basira.data.domain.DataErrors;
import com.basira.data.search.ModelClient;
import com.basira.data.support.Guard;
import com.basira.data.support.OrgScope;
import com.basira.data.support.Sql;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 知识库（数据知识服务详细设计第 9 章）。资料（人员上传的文本、已处理素材的转写/译文、签发的报告）切分为段落；
 * 检索按关键词、语义（pgvector）或两者融合，范围是本组织和公共知识（行级安全）。段落向量由后台任务调用模型引擎生成。
 */
public class KnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeService.class);
    public static final int MAX_CHARS = 500_000;
    static final int TARGET = 700;
    static final int HARD = 1200;
    private static final Pattern BLANK = Pattern.compile("\\n\\s*\\n");
    private static final Pattern HEADING = Pattern.compile("^(#{1,6}\\s+.+|第[一二三四五六七八九十百0-9]+[章节条部分][^。！？.!?]{0,40}|[一二三四五六七八九十]+、[^。！？.!?]{1,40})$");
    private static final Pattern SENTENCE_END = Pattern.compile("(?<=[。！？!?；;.])\\s*");
    static final int RRF_K = 60;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TransactionTemplate readTx;
    private final OrgScope orgScope;
    private final Clock clock;
    private ModelClient model;
    private boolean pgvector;

    public KnowledgeService(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.readTx = new TransactionTemplate(tx.getTransactionManager());
        this.readTx.setReadOnly(true);
        this.orgScope = orgScope;
        this.clock = clock;
    }

    private List<String> classificationLevels = List.of("UNCLASSIFIED", "INTERNAL", "CONFIDENTIAL", "SECRET");

    public void setClassificationLevels(List<String> levels) {
        this.classificationLevels = List.copyOf(levels);
    }

    public void setModel(ModelClient model, boolean pgvector) {
        this.model = model;
        this.pgvector = pgvector;
    }

    // ---------------------------------------------------------------- 文档

    /** 人员上传：{@code {title, text | asset_id, classification?, language?, tags?}}。 */
    public Map<String, Object> create(Map<String, Object> in) {
        BasiraContext ctx = Guard.write();
        String title = str(in.get("title"));
        String assetId = str(in.get("asset_id"));
        String text = str(in.get("text"));
        List<String> tags = in.get("tags") instanceof Collection<?> c ? c.stream().map(String::valueOf).map(String::strip)
                .filter(s -> !s.isEmpty() && s.length() <= 40).distinct().limit(20).toList() : List.of();
        return tx.execute(s -> {
            String body = text;
            String t = title;
            String classification = str(in.get("classification"));
            String language = str(in.get("language"));
            if (assetId != null) {
                Map<String, Object> a = jdbc.queryForList("""
                        SELECT title, classification, language FROM da_asset WHERE id = ? AND status = 'PROCESSED'""", assetId)
                        .stream().findFirst().orElseThrow(() -> new BasiraException(DataErrors.ASSET_NOT_FOUND));
                List<String> segs = jdbc.queryForList("""
                        SELECT coalesce(text, '') || CASE WHEN translation IS NOT NULL THEN E'\\n' || translation ELSE '' END
                        FROM da_segment WHERE asset_id = ? AND superseded_by IS NULL ORDER BY seq""", String.class, assetId);
                body = String.join("\n\n", segs);
                t = t == null ? (String) a.get("title") : t;
                String assetLevel = (String) a.get("classification");
                // 由素材复制的文档密级不得低于素材（评审 Z03：不能借知识库把机密素材改成低密级）
                if (classification != null && assetLevel != null
                        && classificationLevels.indexOf(classification) < classificationLevels.indexOf(assetLevel)) {
                    throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "classification"));
                }
                classification = classification == null ? assetLevel : classification;
                language = language == null ? (String) a.get("language") : language;
            }
            if (t == null || t.length() > 300) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "title"));
            }
            // 密级只能取平台密级表中的值：自由文本会让问答按“内部”外发
            if (classification != null && !classificationLevels.contains(classification)) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "classification"));
            }
            if (body == null || body.isBlank() || body.length() > MAX_CHARS) {
                throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.kb.text", MAX_CHARS));
            }
            return insert(ctx.orgId(), assetId == null ? "UPLOAD" : "ASSET", assetId, t, classification, language, tags,
                    ctx.actorId(), chunk(body));
        });
    }

    private Map<String, Object> insert(String orgId, String sourceType, String sourceId, String title, String classification,
                                       String language, List<String> tags, String actor, List<Chunk> chunks) {
        Instant now = clock.instant();
        String type = "ASSET".equals(sourceType) ? "UPLOAD" : sourceType;
        if (sourceId != null) {
            String existing = jdbc.queryForList("SELECT id FROM kb_document WHERE org_id = ? AND source_type = ? AND source_id = ?",
                    String.class, orgId, type, sourceId).stream().findFirst().orElse(null);
            if (existing != null) {
                jdbc.update("DELETE FROM da_embedding WHERE owner_type = 'kb_chunk' AND owner_id IN "
                        + "(SELECT id FROM kb_chunk WHERE document_id = ?)", existing);
                jdbc.update("DELETE FROM kb_chunk WHERE document_id = ?", existing);
                jdbc.update("""
                        UPDATE kb_document SET title = ?, classification = ?, language = ?, tags = ?, status = 'ACTIVE',
                          disabled_reason = NULL, chunks = ?, chars = ?, updated_at = ?, version = version + 1 WHERE id = ?""",
                        title, classification, language, Sql.array(tags), chunks.size(), chars(chunks), Sql.ts(now), existing);
                insertChunks(orgId, existing, chunks);
                return get(existing);
            }
        }
        String id = Ids.next("KB");
        jdbc.update("""
                INSERT INTO kb_document (id, org_id, source_type, source_id, title, classification, language, tags, status, chunks,
                  chars, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?, ?, ?)""",
                id, orgId, type, sourceId, title, classification, language, Sql.array(tags), chunks.size(), chars(chunks), actor,
                Sql.ts(now), Sql.ts(now));
        insertChunks(orgId, id, chunks);
        return get(id);
    }

    private void insertChunks(String orgId, String docId, List<Chunk> chunks) {
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            rows.add(new Object[]{Ids.next("KBC"), orgId, docId, i, chunks.get(i).heading(), chunks.get(i).text()});
        }
        jdbc.batchUpdate("INSERT INTO kb_chunk (id, org_id, document_id, ord, heading, text) VALUES (?, ?, ?, ?, ?, ?)", rows);
    }

    private static int chars(List<Chunk> chunks) {
        return chunks.stream().mapToInt(c -> c.text().length()).sum();
    }

    /** 签发的报告进入签发组织的知识库（消费 {@code biz.report.published}，在报告所属组织的上下文和事务中执行）。 */
    public void saveReport(String reportId, Map<String, Object> report) {
        BasiraContext ctx = ContextHolder.require();
        StringBuilder text = new StringBuilder();
        if (report.get("sections") instanceof List<?> sections) {
            for (Object o : sections) {
                if (o instanceof Map<?, ?> m) {
                    String h = str(m.get("title"));
                    if (h != null) {
                        text.append("# ").append(h).append("\n\n");
                    }
                    String c = m.get("content") == null ? null : String.valueOf(m.get("content")).strip();
                    if (c != null && !c.isEmpty()) {
                        text.append(c).append("\n\n");
                    }
                }
            }
        }
        if (text.isEmpty()) {
            return;
        }
        String body = text.length() > MAX_CHARS ? text.substring(0, MAX_CHARS) : text.toString();
        insert(ctx.orgId(), "REPORT", reportId, String.valueOf(report.getOrDefault("title", reportId)),
                str(report.get("classification")), null, List.of("report"), "svc:" + ctx.actorId(), chunk(body));
    }

    /** 报告撤回：知识库中的报告停用。 */
    public void revokeReport(String reportId) {
        jdbc.update("""
                UPDATE kb_document SET status = 'DISABLED', disabled_reason = 'report revoked', updated_at = ?, version = version + 1
                WHERE source_type = 'REPORT' AND source_id = ? AND status = 'ACTIVE'""", Sql.ts(clock.instant()), reportId);
    }

    public Map<String, Object> setStatus(String id, boolean active, String reason, Integer expectedVersion) {
        Guard.write();
        return tx.execute(s -> {
            int n = jdbc.update("""
                    UPDATE kb_document SET status = ?, disabled_reason = ?, updated_at = ?, version = version + 1
                    WHERE id = ? AND org_id = ? AND (?::int IS NULL OR version = ?)""",
                    active ? "ACTIVE" : "DISABLED", active ? null : reason, Sql.ts(clock.instant()), id,
                    ContextHolder.require().orgId(), expectedVersion, expectedVersion);
            if (n == 0) {
                if (jdbc.queryForList("SELECT 1 FROM kb_document WHERE id = ? AND org_id = ?", id,
                        ContextHolder.require().orgId()).isEmpty()) {
                    throw new BasiraException(DataErrors.KB_NOT_FOUND);
                }
                throw new BasiraException(DataErrors.VERSION_CONFLICT);
            }
            if (active) {
                // 重新启用时，之前生成向量失败的段落重新排队
                jdbc.update("UPDATE kb_chunk SET embed_attempts = 0, embed_retry_at = NULL WHERE document_id = ? AND embedded_at IS NULL", id);
            }
            return get(id);
        });
    }

    public List<Map<String, Object>> list(String q, String status, int limit, int offset) {
        Guard.dataOrg();
        String like = q == null ? null : "%" + Sql.likeEscape(q) + "%";
        return readTx.execute(s -> jdbc.query("""
                SELECT * FROM kb_document WHERE (?::text IS NULL OR title ILIKE ?) AND (?::text IS NULL OR status = ?)
                ORDER BY created_at DESC LIMIT ? OFFSET ?""", KnowledgeService::doc, like, like, status, status,
                Math.min(Math.max(limit, 1), 200), Math.max(offset, 0)));
    }

    public Map<String, Object> get(String id) {
        Guard.dataOrg();
        Map<String, Object> d = jdbc.query("SELECT * FROM kb_document WHERE id = ?", KnowledgeService::doc, id).stream()
                .findFirst().orElseThrow(() -> new BasiraException(DataErrors.KB_NOT_FOUND));
        d.put("embedded_chunks", jdbc.queryForObject(
                "SELECT count(*) FROM kb_chunk WHERE document_id = ? AND embedded_at IS NOT NULL", Long.class, id));
        return d;
    }

    public Map<String, Object> detail(String id) {
        return readTx.execute(s -> {
            Map<String, Object> d = get(id);
            d.put("items", jdbc.query("SELECT id, ord, heading, text FROM kb_chunk WHERE document_id = ? ORDER BY ord LIMIT 500",
                    (rs, i) -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("chunk_id", rs.getString("id"));
                        m.put("ord", rs.getInt("ord"));
                        m.put("heading", rs.getString("heading"));
                        m.put("text", rs.getString("text"));
                        return m;
                    }, id));
            return d;
        });
    }

    private static Map<String, Object> doc(ResultSet rs, int i) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("source_type", rs.getString("source_type"));
        m.put("source_id", rs.getString("source_id"));
        m.put("title", rs.getString("title"));
        m.put("classification", rs.getString("classification"));
        m.put("language", rs.getString("language"));
        java.sql.Array tags = rs.getArray("tags");
        m.put("tags", tags == null ? List.of() : List.of((String[]) tags.getArray()));
        m.put("status", rs.getString("status"));
        m.put("disabled_reason", rs.getString("disabled_reason"));
        m.put("chunks", rs.getInt("chunks"));
        m.put("chars", rs.getInt("chars"));
        m.put("created_by", rs.getString("created_by"));
        m.put("created_at", Sql.iso(rs, "created_at"));
        m.put("updated_at", Sql.iso(rs, "updated_at"));
        m.put("version", rs.getInt("version"));
        return m;
    }

    // ---------------------------------------------------------------- 检索

    /** {@code POST /kb/search {q, mode: keyword|semantic|hybrid, limit}}：本组织和公共知识中的段落。模型调用在事务之外。 */
    public Map<String, Object> search(Map<String, Object> in) {
        Guard.dataOrg();
        String q = str(in.get("q"));
        if (q == null || q.length() < 2 || q.length() > 200) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.search.q"));
        }
        int limit = in.get("limit") instanceof Number n ? Math.min(Math.max(1, n.intValue()), 50) : 10;
        String mode = in.get("mode") == null ? "hybrid" : in.get("mode").toString();
        if (!List.of("keyword", "semantic", "hybrid").contains(mode)) {
            throw new BasiraException(DataErrors.BAD_REQUEST, Msg.of("data.field", "mode"));
        }
        float[] vector = null;
        if (!"keyword".equals(mode)) {
            if (model == null || !pgvector) {
                if ("semantic".equals(mode)) {
                    throw new BasiraException(DataErrors.SEMANTIC_UNAVAILABLE);
                }
            } else {
                try {
                    vector = model.embed(q);
                } catch (ModelClient.ModelUnavailable e) {
                    if ("semantic".equals(mode)) {
                        throw new BasiraException(DataErrors.SEMANTIC_UNAVAILABLE);
                    }
                }
            }
        }
        float[] v = vector;
        String m = mode;
        return readTx.execute(s -> {
            List<Map<String, Object>> kw = "semantic".equals(m) ? List.of() : keyword(q, limit * 3);
            List<Map<String, Object>> sem = v == null ? List.of() : semantic(v, limit * 3);
            List<Map<String, Object>> items = fuse(kw, sem, limit);
            return Map.of("items", items, "mode", v == null ? "keyword" : m);
        });
    }

    private List<Map<String, Object>> keyword(String q, int limit) {
        List<String> terms = terms(q);
        StringBuilder score = new StringBuilder("0");
        List<Object> args = new ArrayList<>();
        for (String t : terms) {
            score.append(" + CASE WHEN k.text ILIKE ? THEN 2 ELSE 0 END + CASE WHEN d.title ILIKE ? OR k.heading ILIKE ? THEN 1 ELSE 0 END");
            String like = "%" + Sql.likeEscape(t) + "%";
            args.addAll(List.of(like, like, like));
        }
        List<Object> all = new ArrayList<>(args);
        all.add(limit);
        Sql.timeout(jdbc, 5000);
        try {
            List<Map<String, Object>> rows = jdbc.query("""
                    SELECT * FROM (SELECT k.id, k.document_id, k.org_id, k.ord, k.heading, k.text, d.title, d.classification,
                                          d.source_type, d.source_id, (%s) AS score
                                   FROM kb_chunk k JOIN kb_document d ON d.id = k.document_id WHERE d.status = 'ACTIVE') x
                    WHERE score > 0 ORDER BY score DESC, document_id, ord LIMIT ?""".formatted(score), (rs, i) -> hit(rs, q),
                    all.toArray());
            return rows;
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        }
    }

    private List<Map<String, Object>> semantic(float[] vector, int limit) {
        StringBuilder v = new StringBuilder("[");
        for (int i = 0; i < vector.length; i++) {
            v.append(i == 0 ? "" : ",").append(vector[i]);
        }
        String vec = v.append(']').toString();
        Sql.timeout(jdbc, 5000);
        try {
            return jdbc.query("""
                    WITH near AS (SELECT e.owner_id, e.vec <=> ?::vector AS dist FROM da_embedding e
                                  WHERE e.owner_type = 'kb_chunk' AND e.vec IS NOT NULL ORDER BY e.vec <=> ?::vector LIMIT ?)
                    SELECT k.id, k.document_id, k.org_id, k.ord, k.heading, k.text, d.title, d.classification, d.source_type,
                           d.source_id, 1 - n.dist AS score
                    FROM near n JOIN kb_chunk k ON k.id = n.owner_id JOIN kb_document d ON d.id = k.document_id
                    WHERE d.status = 'ACTIVE' ORDER BY n.dist""", (rs, i) -> hit(rs, null), vec, vec, Math.max(limit, 50));
        } catch (RuntimeException e) {
            throw Sql.translate(e);
        }
    }

    private static Map<String, Object> hit(ResultSet rs, String q) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("chunk_id", rs.getString("id"));
        m.put("document_id", rs.getString("document_id"));
        m.put("org_id", rs.getString("org_id"));
        m.put("title", rs.getString("title"));
        m.put("heading", rs.getString("heading"));
        m.put("ord", rs.getInt("ord"));
        m.put("classification", rs.getString("classification"));
        m.put("source_type", rs.getString("source_type"));
        m.put("source_id", rs.getString("source_id"));
        m.put("text", rs.getString("text"));
        m.put("score", rs.getDouble("score"));
        return m;
    }

    /** RRF 融合：每个段落得分 = Σ 1 / (60 + 名次)。 */
    static List<Map<String, Object>> fuse(List<Map<String, Object>> keyword, List<Map<String, Object>> semantic, int limit) {
        Map<String, Map<String, Object>> items = new LinkedHashMap<>();
        Map<String, Double> scores = new LinkedHashMap<>();
        for (List<Map<String, Object>> list : List.of(keyword, semantic)) {
            for (int i = 0; i < list.size(); i++) {
                String id = (String) list.get(i).get("chunk_id");
                items.putIfAbsent(id, new LinkedHashMap<>(list.get(i)));
                scores.merge(id, 1.0 / (RRF_K + i + 1), Double::sum);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(items.values());
        for (Map<String, Object> m : out) {
            m.put("score", Math.round(scores.get((String) m.get("chunk_id")) * 1e6) / 1e6);
        }
        out.sort((a, b) -> Double.compare((double) b.get("score"), (double) a.get("score")));
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /**
     * 检索词：整句，再按空白和标点切分；中文等不分词的片段（超过 2 字）再取相邻两字（二元组，最多 12 个检索词）。
     * 命中的检索词越多得分越高，没有分词器也能匹配“分隔带宽度”与“两海里宽的分隔带”。
     */
    static List<String> terms(String q) {
        List<String> out = new ArrayList<>();
        out.add(q.strip());
        for (String part : q.split("[\\s\\p{Punct}，。！？、；：“”‘’（）《》]+")) {
            if (part.length() < 2) {
                continue;
            }
            if (!out.contains(part)) {
                out.add(part);
            }
            if (part.length() > 2 && part.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)) {
                for (int i = 0; i + 2 <= part.length(); i++) {
                    String t = part.substring(i, i + 2);
                    if (!out.contains(t)) {
                        out.add(t);
                    }
                }
            }
        }
        return out.size() > 12 ? new ArrayList<>(out.subList(0, 12)) : out;
    }

    // ---------------------------------------------------------------- 向量

    /** 领取一批未生成向量的段落，逐个在其所属组织的上下文中调用模型引擎。返回处理的条数。 */
    public int embedPending(int batch) {
        if (model == null) {
            return 0;
        }
        List<Map<String, Object>> rows = tx.execute(s -> jdbc.queryForList("SELECT * FROM kb_embedding_claim(?)", batch));
        int done = 0;
        List<Map<String, Object>> claimed = rows == null ? List.of() : rows;
        for (int idx = 0; idx < claimed.size(); idx++) {
            Map<String, Object> r = claimed.get(idx);
            String id = (String) r.get("id");
            String org = (String) r.get("org_id");
            try {
                orgScope.run(org, () -> {
                    JsonNode data = model.post("v1/embed", Map.of("texts", List.of(r.get("text")), "purpose", "batch",
                            "input_type", "document"));
                    JsonNode vec = data.path("vectors").path(0);
                    if (!vec.isArray() || vec.isEmpty()) {
                        throw new IllegalStateException("no vector");
                    }
                    Float[] f = new Float[vec.size()];
                    for (int i = 0; i < f.length; i++) {
                        f[i] = (float) vec.get(i).asDouble();
                    }
                    String modelName = data.path("model").asText("default");
                    tx.executeWithoutResult(s -> {
                        jdbc.update("""
                                INSERT INTO da_embedding (id, org_id, owner_type, owner_id, model_name, dims, embedding)
                                VALUES (?, ?, 'kb_chunk', ?, ?, ?, ?)
                                ON CONFLICT (owner_type, owner_id, model_name) DO UPDATE SET embedding = EXCLUDED.embedding,
                                  dims = EXCLUDED.dims""", ps -> {
                            ps.setString(1, Ids.next("EMB"));
                            ps.setString(2, org);
                            ps.setString(3, id);
                            ps.setString(4, modelName);
                            ps.setInt(5, f.length);
                            ps.setArray(6, ps.getConnection().createArrayOf("real", f));
                        });
                        jdbc.update("UPDATE kb_chunk SET embedded_at = ? WHERE id = ?", Sql.ts(clock.instant()), id);
                    });
                });
                done++;
            } catch (com.basira.data.search.ModelClient.ModelUnavailable e) {
                if (e.status() == 0 || e.status() == 429 || e.status() >= 500) {
                    // 模型引擎整体不可用：退回本批剩余的段落，不计次数，稍后再试
                    String[] rest = claimed.subList(idx, claimed.size()).stream().map(x -> (String) x.get("id")).toArray(String[]::new);
                    tx.executeWithoutResult(s -> jdbc.execute((org.springframework.jdbc.core.ConnectionCallback<Void>) c -> {
                        try (var ps = c.prepareStatement("SELECT kb_embedding_release(?)")) {
                            ps.setArray(1, c.createArrayOf("varchar", rest));
                            ps.execute();
                        }
                        return null;
                    }));
                    log.info("Model engine unavailable (HTTP {}), {} chunk(s) will be retried", e.status(), rest.length);
                    break;
                }
                log.warn("Embedding chunk {} failed: HTTP {}", id, e.status());
            } catch (RuntimeException e) {
                log.warn("Embedding chunk {} failed: {}", id, e.toString());
            }
        }
        return done;
    }

    // ---------------------------------------------------------------- 切分

    record Chunk(String heading, String text) {
    }

    /** 按段落切分，合并到约 700 字；超过 1200 字的段落在句末断开。识别 Markdown 标题和“第X章”“一、”式标题。 */
    static List<Chunk> chunk(String text) {
        List<Chunk> out = new ArrayList<>();
        String heading = null;
        StringBuilder cur = new StringBuilder();
        for (String para : BLANK.split(text.replace("\r\n", "\n"))) {
            String p = para.strip();
            if (p.isEmpty()) {
                continue;
            }
            String firstLine = p.lines().findFirst().orElse("");
            if (HEADING.matcher(firstLine).matches()) {
                flush(out, heading, cur);
                heading = firstLine.replaceFirst("^#{1,6}\\s+", "").strip();
                if (heading.length() > 300) {
                    heading = heading.substring(0, 300);
                }
                p = p.substring(firstLine.length()).strip();
                if (p.isEmpty()) {
                    continue;
                }
            }
            for (String piece : split(p)) {
                if (cur.length() > 0 && cur.length() + piece.length() > TARGET) {
                    flush(out, heading, cur);
                }
                if (cur.length() > 0) {
                    cur.append("\n\n");
                }
                cur.append(piece);
            }
        }
        flush(out, heading, cur);
        return out;
    }

    private static List<String> split(String p) {
        if (p.length() <= HARD) {
            return List.of(p);
        }
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (String s : SENTENCE_END.split(p)) {
            while (s.length() > HARD) {
                if (cur.length() > 0) {
                    out.add(cur.toString());
                    cur.setLength(0);
                }
                out.add(s.substring(0, HARD));
                s = s.substring(HARD);
            }
            if (cur.length() + s.length() > TARGET && cur.length() > 0) {
                out.add(cur.toString());
                cur.setLength(0);
            }
            cur.append(s);
        }
        if (cur.length() > 0) {
            out.add(cur.toString());
        }
        return out;
    }

    private static void flush(List<Chunk> out, String heading, StringBuilder cur) {
        if (cur.length() > 0) {
            out.add(new Chunk(heading, cur.toString()));
            cur.setLength(0);
        }
    }

    private static String str(Object o) {
        if (o == null) {
            return null;
        }
        String s = o.toString().strip();
        return s.isEmpty() ? null : s;
    }
}
