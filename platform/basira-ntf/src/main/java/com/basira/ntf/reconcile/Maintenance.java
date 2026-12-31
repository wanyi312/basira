package com.basira.ntf.reconcile;

import com.basira.ntf.config.NtfProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 消息分区：启动时和每天确保未来两个月的分区存在，删除超过保留期（180 天）的分区。 */
@Component
public class Maintenance implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(Maintenance.class);

    private final JdbcTemplate jdbc;
    private final NtfProperties props;

    public Maintenance(JdbcTemplate jdbc, NtfProperties props) {
        this.jdbc = jdbc;
        this.props = props;
    }

    @Override
    public void run(ApplicationArguments args) {
        maintain();
    }

    @Scheduled(cron = "${ntf.maintenance.cron:0 10 2 * * *}")
    public void maintain() {
        try {
            alone("ntf-partitions", () -> jdbc.execute("SELECT ntf_maintain_partitions(2, " + props.getMaintenance().getMessageRetention().toDays() + ")"));
        } catch (RuntimeException e) {
            log.error("Partition maintenance failed", e);
        }
    }

    /** 多副本时只由一个实例执行（评审 R8-P10）。 */
    private void alone(String job, Runnable task) {
        com.basira.sdk.data.ClusterLock.runAlone(jdbc.getDataSource(), job, task);
    }
}
