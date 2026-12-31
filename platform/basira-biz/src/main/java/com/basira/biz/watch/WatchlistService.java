package com.basira.biz.watch;

import com.basira.biz.domain.BizErrors;
import com.basira.biz.support.Json;
import com.basira.biz.support.Sql;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.id.Ids;
import com.basira.sdk.core.text.MatchKeys;
import com.basira.sdk.event.EventPublisher;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * 关注范围（2.2）：关注的实体、关键词、识别码、地理区域。决定公共图谱的哪些变化要提醒本组织，以及内容规则中的
 * {@code watchlist_hit} 条件。修改后发出 {@code biz.watchlist.changed}，各实例刷新关注范围索引。
 */
public class WatchlistService {

    public static final String EDIT = "biz.watchlist:edit";

    private final JdbcTemplate jdbc;
    private final EventPublisher events;
    private final WatchIndex index;
    private final Clock clock;

    public WatchlistService(JdbcTemplate jdbc, EventPublisher events, WatchIndex index, Clock clock) {
        this.jdbc = jdbc;
        this.events = events;
        this.index = index;
        this.clock = clock;
    }

    public List<Map<String, Object>> list() {
        return jdbc.query("SELECT * FROM biz_watchlist ORDER BY updated_at DESC", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", rs.getString("id"));
            m.put("name", rs.getString("name"));
            m.put("status", rs.getString("status"));
            m.put("version", rs.getInt("version"));
            m.put("updated_at", Sql.iso(rs, "updated_at"));
            m.put("items", items(rs.getString("id")));
            return m;
        });
    }

    private List<Map<String, Object>> items(String id) {
        return jdbc.query("SELECT * FROM biz_watchlist_item WHERE watchlist_id = ? ORDER BY id", (rs, i) -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", rs.getString("kind"));
            m.put("value", rs.getString("value"));
            m.put("area", Sql.map(rs, "area"));
            return m;
        }, id);
    }

    @Transactional
    public Map<String, Object> create(Map<String, Object> body) {
        String id = Ids.next("WL");
        jdbc.update("""
                INSERT INTO biz_watchlist (id, org_id, name, status, created_by, updated_at) VALUES (?, ?, ?, 'ACTIVE', ?, ?)""",
                id, ContextHolder.require().orgId(), Json.text(body, "name", 128, true), ContextHolder.require().actorId(),
                Sql.ts(clock.instant()));
        writeItems(id, body.get("items"));
        changed(id);
        return get(id);
    }

    /** 整体替换名称、状态和条目（乐观锁）。 */
    @Transactional
    public Map<String, Object> update(String id, Map<String, Object> body) {
        int expected = Json.expectedVersion(body);
        String status = body.get("status") == null ? null : String.valueOf(body.get("status"));
        if (status != null && !List.of("ACTIVE", "DISABLED").contains(status)) {
            throw Json.bad("status");
        }
        int n = jdbc.update("""
                UPDATE biz_watchlist SET name = coalesce(?, name), status = coalesce(?, status), updated_at = ?, version = version + 1
                WHERE id = ? AND version = ?""", Json.text(body, "name", 128, false), status, Sql.ts(clock.instant()), id, expected);
        if (n == 0) {
            get(id);
            throw new BasiraException(BizErrors.VERSION_CONFLICT);
        }
        if (body.containsKey("items")) {
            jdbc.update("DELETE FROM biz_watchlist_item WHERE watchlist_id = ?", id);
            writeItems(id, body.get("items"));
        }
        changed(id);
        return get(id);
    }

    public Map<String, Object> get(String id) {
        return list().stream().filter(m -> id.equals(m.get("id"))).findFirst()
                .orElseThrow(() -> new BasiraException(BizErrors.NOT_FOUND));
    }

    private void writeItems(String id, Object raw) {
        List<Map<String, Object>> items = Json.maps(raw, "items");
        if (items.size() > 1000) {
            throw Json.bad("items");
        }
        String org = ContextHolder.require().orgId();
        for (Map<String, Object> it : items) {
            String kind = Json.text(it, "kind", 16, true);
            String value = null;
            Map<String, Object> area = null;
            switch (kind) {
                case "ENTITY" -> value = Json.text(it, "value", 40, true);
                case "KEYWORD" -> {
                    value = Json.text(it, "value", 128, true).toLowerCase();
                    if (value.length() < 2) {
                        throw Json.bad("items");
                    }
                }
                case "IDENTIFIER" -> {
                    // value 为 "类型:识别码"，如 "mmsi:412345678"，按 SDK 的规则归一化为匹配键
                    String v = Json.text(it, "value", 128, true);
                    int c = v.indexOf(':');
                    if (c <= 0) {
                        throw Json.bad("items");
                    }
                    try {
                        value = MatchKeys.identifierKey(v.substring(0, c), v.substring(c + 1));
                    } catch (IllegalArgumentException e) {
                        throw Json.bad("items");
                    }
                    if (value == null) {
                        throw Json.bad("items");
                    }
                }
                case "AREA" -> area = Area.parse(it.get("area"), "items").toMap();
                default -> throw Json.bad("items");
            }
            jdbc.update("INSERT INTO biz_watchlist_item (id, org_id, watchlist_id, kind, value, area) VALUES (?, ?, ?, ?, ?, ?)",
                    Ids.next("WLI"), org, id, kind, value, area == null ? null : Sql.jsonb(area));
        }
    }

    private void changed(String id) {
        events.publish("biz.events", id, "biz.watchlist.changed", Map.of("watchlist_id", id));
        index.invalidate();
    }
}
