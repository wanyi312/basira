package com.basira.biz.watch;

import com.basira.biz.config.BizProperties;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 关注范围索引（2.2）：所有组织的关注条目按实体 ID、识别码匹配键、关键词、区域建立倒排，保存在内存中。
 * 设计中放在 Redis；数据量（组织数 × 条目数）不大，每个实例各自从数据库加载（经只返回条目的数据库函数），
 * 收到 {@code biz.watchlist.changed} 或超过刷新间隔时重新加载。
 */
public class WatchIndex {

    /** 一次匹配的输入：素材或图谱变化涉及的实体、识别码、文本、坐标。 */
    public record Probe(Collection<String> entityIds, Collection<String> keys, String text, List<double[]> points) {
    }

    private record Snapshot(Instant loadedAt, Map<String, Set<String>> byEntity, Map<String, Set<String>> byKey,
                            Map<String, Set<String>> keywords, List<Map.Entry<String, Area>> areas) {
    }

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final BizProperties props;
    private volatile Snapshot snap;

    public WatchIndex(JdbcTemplate jdbc, ObjectMapper json, Clock clock, BizProperties props) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.props = props;
    }

    public void invalidate() {
        snap = null;
    }

    private Snapshot snapshot() {
        Snapshot s = snap;
        if (s == null || s.loadedAt().plus(props.getWatchRefresh()).isBefore(clock.instant())) {
            s = load();
            snap = s;
        }
        return s;
    }

    private Snapshot load() {
        Map<String, Set<String>> byEntity = new HashMap<>();
        Map<String, Set<String>> byKey = new HashMap<>();
        Map<String, Set<String>> keywords = new HashMap<>();
        List<Map.Entry<String, Area>> areas = new ArrayList<>();
        jdbc.query("SELECT org_id, kind, value, area::text AS area FROM biz_watch_items()", rs -> {
            String org = rs.getString(1);
            String v = rs.getString(3);
            switch (rs.getString(2)) {
                case "ENTITY" -> byEntity.computeIfAbsent(v, k -> new LinkedHashSet<>()).add(org);
                case "IDENTIFIER" -> byKey.computeIfAbsent(v, k -> new LinkedHashSet<>()).add(org);
                case "KEYWORD" -> keywords.computeIfAbsent(org, k -> new LinkedHashSet<>()).add(v);
                case "AREA" -> {
                    try {
                        areas.add(Map.entry(org, Area.parse(json.readValue(rs.getString(4), new TypeReference<Map<String, Object>>() { }),
                                "area")));
                    } catch (Exception ignored) {
                        // 写入时已校验
                    }
                }
                default -> { }
            }
        });
        return new Snapshot(clock.instant(), byEntity, byKey, keywords, areas);
    }

    /** 命中的组织及原因。 */
    public Map<String, List<String>> match(Probe p) {
        Snapshot s = snapshot();
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String e : p.entityIds()) {
            s.byEntity().getOrDefault(e, Set.of()).forEach(o -> out.computeIfAbsent(o, k -> new ArrayList<>()).add("entity:" + e));
        }
        for (String k : p.keys()) {
            s.byKey().getOrDefault(k, Set.of()).forEach(o -> out.computeIfAbsent(o, x -> new ArrayList<>()).add("identifier:" + k));
        }
        if (p.text() != null && !p.text().isBlank()) {
            String t = p.text().toLowerCase();
            s.keywords().forEach((org, words) -> words.stream().filter(t::contains).findFirst()
                    .ifPresent(w -> out.computeIfAbsent(org, x -> new ArrayList<>()).add("keyword:" + w)));
        }
        for (double[] pt : p.points()) {
            for (Map.Entry<String, Area> a : s.areas()) {
                if (a.getValue().contains(pt[0], pt[1])) {
                    List<String> r = out.computeIfAbsent(a.getKey(), x -> new ArrayList<>());
                    if (!r.contains("area")) {
                        r.add("area");
                    }
                }
            }
        }
        return out;
    }
}
