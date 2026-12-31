package com.basira.data.geo;

import com.basira.data.graph.GraphService;
import com.basira.data.ontology.OntologyStore;
import com.basira.data.support.Guard;
import com.basira.data.support.OrgScope;
import com.basira.data.support.Sql;
import com.basira.sdk.data.ClusterLock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * 启动时导入离线地名库；定时给还没有坐标的地点类实体按地名库自动采用坐标（doc/航迹参与交叉印证设计.md 3.1）。
 * 每个实体对同一版地名库只检查一次；没有唯一候选的留给人在界面上确认。
 */
public class GeoAutoFill {

    private static final Logger log = LoggerFactory.getLogger(GeoAutoFill.class);
    static final int BATCH = 500;

    private final JdbcTemplate jdbc;
    private final Gazetteer gazetteer;
    private final GraphService graph;
    private final OntologyStore ontology;
    private final OrgScope orgScope;

    public GeoAutoFill(JdbcTemplate jdbc, Gazetteer gazetteer, GraphService graph, OntologyStore ontology, OrgScope orgScope) {
        this.jdbc = jdbc;
        this.gazetteer = gazetteer;
        this.graph = graph;
        this.ontology = ontology;
        this.orgScope = orgScope;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void load() {
        try {
            ClusterLock.runAlone(jdbc.getDataSource(), "data-gazetteer-load", gazetteer::load);
        } catch (RuntimeException e) {
            log.warn("Gazetteer load failed: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${data.gazetteer.fill-interval:300000}", initialDelayString = "${data.gazetteer.fill-initial-delay:60000}")
    public void fill() {
        try {
            ClusterLock.runAlone(jdbc.getDataSource(), "data-gazetteer-fill", () -> {
                int[] n = run(BATCH);
                if (n[0] + n[2] > 0) {
                    log.info("Gazetteer: {} location(s) checked, {} filled, {} earlier fill(s) cleared on recheck", n[0], n[1], n[2]);
                }
            });
        } catch (RuntimeException e) {
            log.warn("Gazetteer fill failed: {}", e.toString());
        }
    }

    /** 检查一批：返回 {检查数, 写入数, 复核后清除数}。先复核以前自动采用的，再给没有坐标的实体采用。 */
    public int[] run(int max) {
        String v = gazetteer.version();
        if (v == null) {
            return new int[] {0, 0, 0};
        }
        int cleared = 0;
        for (String[] d : jdbc.query("SELECT id, org_id FROM gr_entities_geo_auto(?, ?)",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, v, max)) {
            try {
                if (Boolean.TRUE.equals(orgScope.callWith(d[1], Set.of(Guard.PUBLIC_WRITE), () -> graph.recheckAutoGeo(d[0])))) {
                    cleared++;
                }
            } catch (RuntimeException e) {
                log.debug("Gazetteer recheck skipped {}: {}", d[0], e.toString());
            }
        }
        Set<String> types = ontology.current().withDescendants("location");
        List<String[]> due = jdbc.query("SELECT id, org_id FROM gr_entities_need_geo(?, ?, ?)",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2)}, Sql.array(types), v, max);
        int filled = 0;
        List<String> checked = new ArrayList<>();
        for (String[] d : due) {
            try {
                if (Boolean.TRUE.equals(orgScope.callWith(d[1], Set.of(Guard.PUBLIC_WRITE), () -> graph.fillGeoFromGazetteer(d[0])))) {
                    filled++;
                } else {
                    checked.add(d[0]);
                }
            } catch (RuntimeException e) {
                // 例如组织已归档：记为已检查，避免每轮重试
                checked.add(d[0]);
                log.debug("Gazetteer fill skipped {}: {}", d[0], e.toString());
            }
        }
        if (!checked.isEmpty()) {
            jdbc.query("SELECT gr_mark_geo_checked(?, ?)", rs -> { }, Sql.array(checked), v);
        }
        return new int[] {due.size(), filled, cleared};
    }
}
