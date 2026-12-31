package com.basira.biz.excerpt;

import com.basira.biz.client.DataClient;
import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 证据池：分析员从素材原文或转写中摘出的片段（文档情报中心、音频分析台）。只属于本组织；素材必须是本组织能读到的
 * （本组织或公共素材），由数据/知识服务按调用者的组织检查。
 */
public class ExcerptService {

    public static final String EDIT = "biz.assessment:edit";
    static final int MAX_PER_ASSET = 200;

    private final JdbcTemplate jdbc;
    private final DataClient data;
    private final Clock clock;

    public ExcerptService(JdbcTemplate jdbc, DataClient data, Clock clock) {
        this.jdbc = jdbc;
        this.data = data;
        this.clock = clock;
    }

    public List<Map<String, Object>> list(String assetId) {
        if (assetId == null || assetId.isBlank() || assetId.length() > 40) {
            throw Json.bad("asset_id");
        }
        return jdbc.query("SELECT * FROM biz_excerpt WHERE asset_id = ? ORDER BY created_at", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("asset_id", rs.getString("asset_id"));
            m.put("segment_id", rs.getString("segment_id"));
            m.put("start_ms", Sql.lng(rs, "start_ms"));
            m.put("end_ms", Sql.lng(rs, "end_ms"));
            m.put("text", rs.getString("text"));
            m.put("note", rs.getString("note"));
            m.put("created_by", rs.getString("created_by"));
            m.put("created_at", Sql.iso(rs, "created_at"));
            return m;
        }, assetId);
    }

    public Map<String, Object> create(Map<String, Object> body) {
        String assetId = Json.text(body, "asset_id", 40, true);
        String text = Json.text(body, "text", 4000, true);
        String note = Json.text(body, "note", 1000, false);
        String segmentId = Json.text(body, "segment_id", 40, false);
        Integer start = Json.integer(body, "start_ms", 0, Integer.MAX_VALUE, false);
        Integer end = Json.integer(body, "end_ms", 0, Integer.MAX_VALUE, false);
        if (start != null && end != null && end < start) {
            throw Json.bad("end_ms");
        }
        // 素材不可读时数据/知识服务返回 404
        data.asset(assetId);
        Integer n = jdbc.queryForObject("SELECT count(*) FROM biz_excerpt WHERE asset_id = ?", Integer.class, assetId);
        if (n != null && n >= MAX_PER_ASSET) {
            throw Json.bad("asset_id");
        }
        String id = Ids.next("EXC");
        jdbc.update("""
                INSERT INTO biz_excerpt (id, org_id, asset_id, segment_id, start_ms, end_ms, text, note, created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, ContextHolder.require().orgId(), assetId, segmentId,
                start == null ? null : start.longValue(), end == null ? null : end.longValue(), text, note,
                ContextHolder.require().actorId(), Sql.ts(clock.instant()));
        return list(assetId).stream().filter(m -> id.equals(m.get("id"))).findFirst().orElseThrow();
    }

    public void delete(String id) {
        if (jdbc.update("DELETE FROM biz_excerpt WHERE id = ?", id) == 0) {
            throw new BasiraException(BizErrors.NOT_FOUND);
        }
    }
}
