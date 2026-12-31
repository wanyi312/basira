package com.basira.model.provider;

import com.basira.model.config.ModelProperties;
import com.basira.model.job.JobService;
import com.basira.model.support.OrgScope;
import com.basira.model.support.Sql;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.event.EventPublisher;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 积压提醒（4.5）：某能力因模型繁忙等待的步骤数超过阈值，或最早的一个已等待超过阈值时，发出 {@code me.capacity.backlog}
 * （通知系统管理员：需要加并发、加提供方或提高云服务限额）。每个能力每小时最多一次，多实例去重。
 */
public class CapacityMonitor {

    private static final Logger log = LoggerFactory.getLogger(CapacityMonitor.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final EventPublisher events;
    private final ModelProperties.Capacity props;
    private final Clock clock;

    public CapacityMonitor(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, EventPublisher events,
                           ModelProperties.Capacity props, Clock clock) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.events = events;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelayString = "${model.capacity.check-ms:60000}", initialDelayString = "${model.capacity.check-ms:60000}")
    public void scheduled() {
        try {
            check();
        } catch (RuntimeException e) {
            log.warn("Capacity check failed: {}", e.toString());
        }
    }

    /** @return 本次发出的提醒数 */
    public int check() {
        Instant now = clock.instant();
        Instant hour = now.truncatedTo(ChronoUnit.HOURS);
        Integer sent = orgScope.call(Orgs.PLATFORM, () -> tx.execute(s -> {
            int n = 0;
            for (Map<String, Object> r : jdbc.queryForList("SELECT * FROM me_capacity_backlog(?)",
                    Sql.ts(now.minus(Duration.ofHours(24))))) {
                long waiting = ((Number) r.get("waiting")).longValue();
                Instant oldest = r.get("oldest") instanceof Timestamp t ? t.toInstant() : null;
                long ageS = oldest == null ? 0 : Duration.between(oldest, now).toSeconds();
                if (waiting == 0 || (waiting < props.getBacklogAlertSteps() && ageS < props.getBacklogAlertAge().toSeconds())) {
                    continue;
                }
                String capability = (String) r.get("capability");
                int inserted = jdbc.update("""
                        INSERT INTO me_capacity_notice (capability, hour) VALUES (?, ?) ON CONFLICT DO NOTHING""",
                        capability, Sql.ts(hour));
                if (inserted == 0) {
                    continue;
                }
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("capability", capability);
                d.put("waiting", waiting);
                d.put("oldest_wait_minutes", ageS / 60);
                d.put("skipped_busy_24h", ((Number) r.get("skipped")).longValue());
                events.publish(JobService.TOPIC, capability, "me.capacity.backlog", d);
                n++;
            }
            return n;
        }));
        return sent == null ? 0 : sent;
    }
}
