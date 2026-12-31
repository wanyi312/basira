package com.basira.biz.corroboration;

import com.basira.biz.outbound.Outbound;
import com.basira.biz.support.OrgScope;
import com.basira.biz.support.OrgStatus;
import com.basira.biz.support.Sql;
import com.basira.biz.track.TrackFeatureStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 航迹侧触发（doc/航迹参与交叉印证设计.md 4.1）：航迹出现新特征时，找出关注这条航迹（两端实体对应）或这个位置
 * （关系涉及的地点）、时间窗重叠的关系，按组织登记重新印证。关注点在每次印证时写入 biz_corroboration_watch。
 * 同一关系 {@link #QUIET} 内只触发一次，避免一条绕圈的航迹每批都触发。
 */
public class CorroborationWatch {

    private static final Logger log = LoggerFactory.getLogger(CorroborationWatch.class);
    static final Duration QUIET = Duration.ofMinutes(15);
    static final Duration RETENTION = Duration.ofDays(30);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Outbound outbound;
    private final OrgScope orgScope;
    private final OrgStatus orgStatus;
    private final Clock clock;

    public CorroborationWatch(JdbcTemplate jdbc, TransactionTemplate tx, Outbound outbound, OrgScope orgScope, OrgStatus orgStatus,
                              Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.outbound = outbound;
        this.orgScope = orgScope;
        this.orgStatus = orgStatus;
        this.clock = clock;
    }

    /** 一批特征命中（同一航迹）。返回登记了重新印证的关系数。失败只记日志：特征照常保存。 */
    public int onFeatures(String trackKey, List<TrackFeatureStore.Hit> hits) {
        Instant from = null;
        Instant to = null;
        double minLat = 90;
        double maxLat = -90;
        double minLng = 180;
        double maxLng = -180;
        for (TrackFeatureStore.Hit h : hits) {
            from = from == null || h.ts().isBefore(from) ? h.ts() : from;
            to = to == null || h.ts().isAfter(to) ? h.ts() : to;
            if (h.lat() != null && h.lng() != null) {
                minLat = Math.min(minLat, h.lat());
                maxLat = Math.max(maxLat, h.lat());
                minLng = Math.min(minLng, h.lng());
                maxLng = Math.max(maxLng, h.lng());
            }
        }
        if (from == null) {
            return 0;
        }
        if (minLat > maxLat) {
            // 没有位置：只按航迹键找（范围设成不可能命中）
            minLat = 1000;
            maxLat = 1000;
            minLng = 1000;
            maxLng = 1000;
        }
        try {
            Map<String, Set<String>> byOrg = new LinkedHashMap<>();
            jdbc.query("SELECT org_id, relation_id FROM biz_corroboration_watch_hits(?, ?, ?, ?, ?, ?, ?, ?, ?::interval)", rs -> {
                byOrg.computeIfAbsent(rs.getString(1), k -> new LinkedHashSet<>()).add(rs.getString(2));
            }, trackKey, Sql.ts(from), Sql.ts(to), minLat, maxLat, minLng, maxLng, Sql.ts(clock.instant()), QUIET.toSeconds() + " seconds");
            int n = 0;
            for (Map.Entry<String, Set<String>> e : byOrg.entrySet()) {
                if (orgStatus != null && orgStatus.isDisabled(e.getKey())) {
                    continue;
                }
                List<String> ids = new ArrayList<>(e.getValue());
                orgScope.run(e.getKey(), () -> tx.executeWithoutResult(s ->
                        outbound.enqueue("recorroborate", "track:" + trackKey, Map.of("relation_ids", ids, "track_key", trackKey))));
                n += ids.size();
            }
            if (n > 0) {
                log.info("Track {} features re-corroborate {} relation(s) in {} org(s)", trackKey, n, byOrg.size());
            }
            return n;
        } catch (RuntimeException ex) {
            log.warn("Track {} corroboration trigger failed: {}", trackKey, ex.toString());
            return 0;
        }
    }

    /** 清理时间窗结束 30 天以上的关注点。 */
    public int purge() {
        Integer n = jdbc.queryForObject("SELECT biz_corroboration_watch_purge(?)", Integer.class, Sql.ts(clock.instant().minus(RETENTION)));
        return n == null ? 0 : n;
    }
}
