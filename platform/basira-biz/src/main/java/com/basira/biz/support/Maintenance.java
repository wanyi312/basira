package com.basira.biz.support;

import com.basira.biz.alert.AlertService;
import com.basira.biz.approval.ApprovalEngine;
import com.basira.biz.outbound.Outbound;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 定时任务（{@code biz.scheduler=true} 的实例）：执行到期的异步调用、审批超时提醒、告警时限提醒。
 * 每一项在所属组织的上下文和单独的事务中执行（行锁防止多实例重复处理）。
 */
public class Maintenance {

    private static final Logger log = LoggerFactory.getLogger(Maintenance.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final Outbound outbound;
    private final ApprovalEngine approvals;
    private final AlertService alerts;
    private final Clock clock;

    public Maintenance(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, Outbound outbound, ApprovalEngine approvals,
                       AlertService alerts, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.outbound = outbound;
        this.approvals = approvals;
        this.alerts = alerts;
        this.clock = clock;
    }

    private com.basira.biz.rule.FactLog factLog;

    public void setFactLog(com.basira.biz.rule.FactLog factLog) {
        this.factLog = factLog;
    }

    private com.basira.biz.track.TrackFeatureStore trackFeatures;

    public void setTrackFeatures(com.basira.biz.track.TrackFeatureStore trackFeatures) {
        this.trackFeatures = trackFeatures;
    }

    private com.basira.biz.corroboration.CorroborationWatch corroborationWatch;

    public void setCorroborationWatch(com.basira.biz.corroboration.CorroborationWatch w) {
        this.corroborationWatch = w;
    }

    /** 规则事实保留 7 天（试运行用）。 */
    @Scheduled(cron = "${biz.fact-purge-cron:0 41 3 * * *}")
    public void purgeFacts() {
        if (trackFeatures != null) {
            try {
                alone("biz-track-feature-purge", trackFeatures::purge);
            } catch (RuntimeException e) {
                log.warn("Track feature purge failed: {}", e.toString());
            }
        }
        if (corroborationWatch != null) {
            try {
                alone("biz-corroboration-watch-purge", corroborationWatch::purge);
            } catch (RuntimeException e) {
                log.warn("Corroboration watch purge failed: {}", e.toString());
            }
        }
        if (factLog == null) {
            return;
        }
        try {
            alone("biz-fact-purge", factLog::purge);
        } catch (RuntimeException e) {
            log.warn("Rule fact purge failed: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${biz.outbound-interval:5000}", initialDelayString = "${biz.outbound-interval:5000}")
    public void outbound() {
        try {
            outbound.runDue(100);
        } catch (RuntimeException e) {
            log.warn("Outbound run failed: {}", e.toString());
        }
    }

    @Scheduled(fixedDelayString = "${biz.reminder-interval:60000}", initialDelayString = "${biz.reminder-interval:60000}")
    public void reminders() {
        alone("biz-reminders", () -> {
            overdueTasks();
            slaBreaches();
        });
    }

    public int overdueTasks() {
        return each("SELECT id, org_id FROM biz_overdue_tasks(?, 200)", approvals::overdue);
    }

    public int slaBreaches() {
        return each("SELECT id, org_id FROM biz_sla_due(?, 200)", alerts::slaBreached);
    }

    private int each(String sql, java.util.function.Consumer<String> action) {
        List<Map<String, Object>> due = jdbc.queryForList(sql, Sql.ts(clock.instant()));
        int n = 0;
        for (Map<String, Object> d : due) {
            try {
                orgScope.run((String) d.get("org_id"), () -> tx.executeWithoutResult(s -> action.accept((String) d.get("id"))));
                n++;
            } catch (RuntimeException e) {
                log.warn("Reminder for {} failed: {}", d.get("id"), e.toString());
            }
        }
        return n;
    }

    /** 多副本时只由一个实例执行（评审 R8-P10）。 */
    private void alone(String job, Runnable task) {
        com.basira.sdk.data.ClusterLock.runAlone(jdbc.getDataSource(), job, task);
    }
}
