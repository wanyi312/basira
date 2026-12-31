package com.basira.model.support;

import com.basira.model.ontology.OntologyStore;
import com.basira.sdk.context.Orgs;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/** 定时任务：清除作业结束 7 天后的中间结果、过期用量；启动时预取本体。多实例同时执行也是安全的。 */
public class Maintenance {

    private static final Logger log = LoggerFactory.getLogger(Maintenance.class);
    public static final int OUTPUT_DAYS = 7;
    public static final int USAGE_DAYS = 400;

    private final JdbcTemplate jdbc;
    private final OrgScope orgScope;
    private final OntologyStore ontology;

    public Maintenance(JdbcTemplate jdbc, OrgScope orgScope, OntologyStore ontology) {
        this.jdbc = jdbc;
        this.orgScope = orgScope;
        this.ontology = ontology;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmUp() {
        try {
            orgScope.run(Orgs.PLATFORM, () -> ontology.refresh(null));
        } catch (RuntimeException e) {
            log.warn("Ontology warm-up failed: {}", e.toString());
        }
    }

    static final int COPILOT_DAYS = 90;

    @Scheduled(cron = "${model.maintenance.cron:0 23 3 * * *}")
    public void cleanup() {
        try {
            alone("model-maintenance", () -> {
                orgScope.run(Orgs.PLATFORM, () -> jdbc.queryForList("SELECT me_maintain(?, ?)::text", OUTPUT_DAYS, USAGE_DAYS));
                // 问答记录保留 90 天（第 5 章）
                orgScope.run(Orgs.PLATFORM, () -> jdbc.queryForObject("SELECT me_copilot_purge(?)", Integer.class, COPILOT_DAYS));
            });
        } catch (RuntimeException e) {
            log.warn("Model maintenance failed: {}", e.toString());
        }
    }

    /** 多副本时只由一个实例执行（评审 R8-P10）。 */
    private void alone(String job, Runnable task) {
        com.basira.sdk.data.ClusterLock.runAlone(jdbc.getDataSource(), job, task);
    }
}
