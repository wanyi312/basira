package com.basira.audit.support;

import com.basira.audit.alert.AlertService;
import com.basira.audit.alert.RuleSettings;
import com.basira.audit.chain.AnchorService;
import com.basira.audit.chain.ChainVerifier;
import com.basira.audit.config.AuditProperties;
import com.basira.audit.export.ExportService;
import com.basira.sdk.context.Orgs;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 定时任务（都以平台组织的服务身份执行；多实例时各任务本身幂等）：
 * 分区预建、每日锚点与前一天的校验、序号断档告警、存储容量检查、导出任务执行。
 */
public class Maintenance {

    private static final Logger log = LoggerFactory.getLogger(Maintenance.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final AnchorService anchors;
    private final ChainVerifier verifier;
    private final AlertService alerts;
    private final RuleSettings settings;
    private final ExportService exports;
    private final AuditProperties props;
    private final Clock clock;
    private final com.basira.audit.archive.ArchiveService archives;

    public Maintenance(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, AnchorService anchors,
                       ChainVerifier verifier, AlertService alerts, RuleSettings settings, ExportService exports,
                       AuditProperties props, Clock clock, com.basira.audit.archive.ArchiveService archives) {
        this.archives = archives;
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.anchors = anchors;
        this.verifier = verifier;
        this.alerts = alerts;
        this.settings = settings;
        this.exports = exports;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(cron = "${audit.partition-cron:0 5 0 * * *}", zone = "UTC")
    public void partitions() {
        alone("audit-partitions", () -> orgScope.run(Orgs.PLATFORM, () -> {
            Integer n = tx.execute(s -> jdbc.queryForObject("SELECT au_ensure_partitions(?)", Integer.class,
                    props.getPartitionsAhead()));
            if (n != null && n > 0) {
                log.info("Created {} audit partitions", n);
            }
        }));
    }

    /** 00:10（UTC）为前一天生成锚点，随后校验前一天的记录。 */
    @Scheduled(cron = "${audit.anchor-cron:0 10 0 * * *}", zone = "UTC")
    public void daily() {
        LocalDate day = AnchorService.yesterday(clock);
        alone("audit-anchor", () -> orgScope.run(Orgs.PLATFORM, () -> {
            try {
                anchors.anchor(day);
            } catch (RuntimeException e) {
                log.error("Audit anchor for {} failed", day, e);
            }
            Instant from = day.atStartOfDay(ZoneOffset.UTC).toInstant();
            verifier.verify(from, from.plus(Duration.ofDays(1)), "system");
        }));
    }

    /** 01:30（UTC）归档满保留期的月分区；每小时清除过期的归档恢复副本。 */
    @Scheduled(cron = "${audit.archive-cron:0 30 1 * * *}", zone = "UTC")
    public void archive() {
        alone("audit-archive", () -> orgScope.run(Orgs.PLATFORM, () -> {
            try {
                archives.archiveDue();
            } catch (RuntimeException e) {
                log.error("Audit archiving failed", e);
            }
        }));
    }

    @Scheduled(fixedDelayString = "${audit.restore-purge-ms:3600000}")
    public void purgeRestored() {
        alone("audit-restore-purge", () -> orgScope.run(Orgs.PLATFORM, () -> {
            int n = archives.purgeRestored();
            if (n > 0) {
                log.info("Purged {} restored archive record(s)", n);
            }
        }));
    }

    /** 超过窗口仍未补齐的断档告警（同一断档只告警一次）。 */
    @Scheduled(fixedDelayString = "${audit.gap-check-ms:60000}")
    public void gaps() {
        orgScope.run(Orgs.PLATFORM, () -> tx.executeWithoutResult(s -> settings.get("SEC-AUDIT-GAP").ifPresent(r -> {
            Instant cutoff = clock.instant().minus(Duration.ofMinutes(r.windowMinutes() == null ? 5 : r.windowMinutes()));
            List<Map<String, Object>> due = jdbc.queryForList("""
                    SELECT producer_instance, expected_seq, received_seq FROM au_gap
                    WHERE resolved_at IS NULL AND alerted_at IS NULL AND detected_at < ? ORDER BY detected_at LIMIT 100
                    FOR UPDATE SKIP LOCKED""", Sql.ts(cutoff));
            for (Map<String, Object> g : due) {
                String inst = (String) g.get("producer_instance");
                alerts.raise("SEC-AUDIT-GAP", "critical", Map.of("producer_instance", inst, "from_seq", g.get("expected_seq"),
                        "to_seq", g.get("received_seq")), "gap:" + inst + ":" + g.get("expected_seq"), List.of(), null);
                jdbc.update("UPDATE au_gap SET alerted_at = ? WHERE producer_instance = ? AND expected_seq = ?",
                        Sql.ts(clock.instant()), inst, g.get("expected_seq"));
            }
        })));
    }

    @Scheduled(fixedDelayString = "${audit.storage-check-ms:3600000}")
    public void storage() {
        long cap = props.getStorageCapacityBytes();
        if (cap <= 0) {
            return;
        }
        alone("audit-storage", () -> orgScope.run(Orgs.PLATFORM, () -> tx.executeWithoutResult(s -> settings.get("SEC-AUDIT-STORAGE").ifPresent(r -> {
            Long used = jdbc.queryForObject("SELECT au_storage_bytes()", Long.class);
            int pct = (int) (100 * (used == null ? 0 : used) / cap);
            if (pct >= r.threshold()) {
                alerts.raise("SEC-AUDIT-STORAGE", pct >= 95 ? "critical" : "high", Map.of("used_percent", pct),
                        "storage", List.of(), Duration.ofHours(24));
            }
        }))));
    }

    @Scheduled(fixedDelayString = "${audit.export.poll-ms:5000}")
    public void exports() {
        if (!props.getExport().isRunnerEnabled()) {
            return;
        }
        orgScope.run(Orgs.PLATFORM, () -> {
            exports.requeueStale(Duration.ofMinutes(30));
            while (exports.runOne()) {
                // 依次执行排队中的任务
            }
        });
    }

    /** 多副本时只由一个实例执行（评审 R8-P10）。 */
    private void alone(String job, Runnable task) {
        com.basira.sdk.data.ClusterLock.runAlone(jdbc.getDataSource(), job, task);
    }
}
