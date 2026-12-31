package com.basira.source.text;

import com.basira.source.adapter.Normalized;
import com.basira.source.data.DataClient;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 文本条目入库（《信源服务详细设计》3.1）：完全重复的跳过；近似重复的入库并标记 {@code near_duplicate_of}；
 * 新条目在数据/知识服务登记，原始内容上传到对象存储后确认完成。在素材所属组织的上下文中调用。
 */
@Component
public class TextIngest {

    public enum Outcome { NEW, NEAR_DUPLICATE, DUPLICATE }

    /** 入库结果和对应的素材（重复时是已有的素材）。 */
    public record Result(Outcome outcome, String assetId) {
    }

    /** 一个信源的公共属性：写入素材元数据。 */
    public record Origin(String orgId, String sourceId, String sourceType, char reliability, String classification) {
    }

    private static final int NEAR_DISTANCE = 3;

    private final JdbcTemplate jdbc;
    private final DataClient data;
    private final ObjectMapper json;
    private final Clock clock;
    private final Duration window;

    public TextIngest(JdbcTemplate jdbc, DataClient data, ObjectMapper json, Clock clock,
                      com.basira.source.config.SourceProperties props) {
        this.jdbc = jdbc;
        this.data = data;
        this.json = json;
        this.clock = clock;
        this.window = props.getFingerprintRetention();
    }

    public Outcome ingest(Origin origin, Normalized.TextItem item) {
        return ingestResult(origin, item).outcome();
    }

    /** 同上；新条目先经 {@code enrich} 补全（见 {@code SourceAdapter.enrich}），去重指纹仍按原条目计算。 */
    public Outcome ingest(Origin origin, Normalized.TextItem item, java.util.function.UnaryOperator<Normalized.TextItem> enrich) {
        return ingestResult(origin, item, enrich).outcome();
    }

    public Result ingestResult(Origin origin, Normalized.TextItem item) {
        return ingestResult(origin, item, java.util.function.UnaryOperator.identity());
    }

    public Result ingestResult(Origin origin, Normalized.TextItem item, java.util.function.UnaryOperator<Normalized.TextItem> enrich) {
        String title = TextCleaner.clean(item.title());
        String body = TextCleaner.clean(item.body());
        String hash = Fingerprints.contentHash(title, body);
        Instant now = clock.instant();
        Timestamp since = Timestamp.from(now.minus(window));
        Integer exists = jdbc.queryForObject("SELECT count(*) FROM src_fingerprint WHERE org_id = ? AND content_hash = ? AND created_at > ?",
                Integer.class, origin.orgId(), hash, since);
        if (exists != null && exists > 0) {
            String existing = jdbc.query("SELECT asset_id FROM src_fingerprint WHERE org_id = ? AND content_hash = ?",
                    rs -> rs.next() ? rs.getString(1) : null, origin.orgId(), hash);
            return new Result(Outcome.DUPLICATE, existing);
        }
        long sim = Fingerprints.simhash(title + " " + body);
        String near = nearDuplicate(origin.orgId(), sim, since);
        Normalized.TextItem full;
        try {
            full = enrich.apply(item);
        } catch (RuntimeException e) {
            full = item;
        }
        if (full != item) {
            // 补全后的正文（新闻全文）：段落之间保留空行，之后的步骤按段落切分
            String fuller = paragraphs(full.body());
            if (!fuller.isBlank()) {
                body = fuller;
            }
        }

        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("external_id", item.externalId());
        meta.put("url", item.url());
        if (!body.isBlank()) {
            // 列表页（工作台“媒体信源”）直接显示，不必读取对象存储中的原始内容
            meta.put("summary", body.length() > 400 ? body.substring(0, 400) + "…" : body);
        }
        meta.put("author", item.author());
        meta.put("published_at", item.publishedAt() == null ? null : item.publishedAt().toString());
        meta.put("source_reliability", String.valueOf(origin.reliability()));
        if (near != null) {
            meta.put("near_duplicate_of", near);
        }
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("source_type", origin.sourceType());
        asset.put("source_id", origin.sourceId());
        asset.put("source_ref", item.url() != null ? item.url() : item.externalId());
        asset.put("title", title);
        asset.put("language", item.language());
        // 素材的时间口径是事件发生的时间：有发布时间用发布时间，否则用采集时间
        asset.put("captured_at", (item.publishedAt() != null && !item.publishedAt().isAfter(now) ? item.publishedAt() : now).toString());
        asset.put("content_hash", hash);
        asset.put("mime_type", "application/json");
        asset.put("classification", origin.classification());
        if (item.lat() != null && item.lng() != null) {
            asset.put("geo", Map.of("lat", item.lat(), "lng", item.lng()));
        }
        asset.put("metadata", meta);

        byte[] raw;
        try {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("title", title);
            doc.put("body", body);
            doc.put("captured_at", now.toString());
            doc.put("raw", full.raw());
            raw = json.writeValueAsBytes(doc);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot serialize raw item", e);
        }
        asset.put("size_bytes", raw.length);

        DataClient.AssetTicket t = data.register(origin.orgId(), asset, true);
        if (!t.existing()) {
            data.put(t.uploadUrl(), raw, "application/json");
            data.complete(origin.orgId(), t.id(), Map.of("size_bytes", raw.length));
        }
        jdbc.update("""
                INSERT INTO src_fingerprint (org_id, content_hash, simhash, b0, b1, b2, b3, asset_id, source_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (org_id, content_hash) DO UPDATE SET created_at = EXCLUDED.created_at, asset_id = EXCLUDED.asset_id""",
                origin.orgId(), hash, sim, Fingerprints.band(sim, 0), Fingerprints.band(sim, 1), Fingerprints.band(sim, 2),
                Fingerprints.band(sim, 3), t.id(), origin.sourceId(), Timestamp.from(now));
        if (t.existing()) {
            return new Result(Outcome.DUPLICATE, t.id());
        }
        return new Result(near != null ? Outcome.NEAR_DUPLICATE : Outcome.NEW, t.id());
    }

    /** 逐段清洗，段落之间空行分隔。 */
    static String paragraphs(String text) {
        if (text == null) {
            return "";
        }
        List<String> out = new java.util.ArrayList<>();
        for (String p : text.split("\\n\\s*\\n")) {
            String t = TextCleaner.clean(p);
            if (t != null && !t.isBlank()) {
                out.add(t);
            }
        }
        return String.join("\n\n", out);
    }

    private String nearDuplicate(String orgId, long sim, Timestamp since) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT simhash, asset_id FROM src_fingerprint
                WHERE org_id = ? AND created_at > ? AND (b0 = ? OR b1 = ? OR b2 = ? OR b3 = ?)
                ORDER BY created_at LIMIT 500""", orgId, since, Fingerprints.band(sim, 0), Fingerprints.band(sim, 1),
                Fingerprints.band(sim, 2), Fingerprints.band(sim, 3));
        for (Map<String, Object> r : rows) {
            if (Fingerprints.hamming(((Number) r.get("simhash")).longValue(), sim) <= NEAR_DISTANCE) {
                return (String) r.get("asset_id");
            }
        }
        return null;
    }

}
