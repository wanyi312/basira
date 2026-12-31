package com.basira.source.support;

import com.basira.source.config.SourceProperties;
import com.basira.source.upload.UploadService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** 后台维护：采集记录分区和过期指纹（每天）、过期和中断的上传（每分钟）。 */
@Component
public class Maintenance implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(Maintenance.class);

    private final JdbcTemplate jdbc;
    private final SourceProperties props;
    private final UploadService uploads;

    public Maintenance(JdbcTemplate jdbc, SourceProperties props, UploadService uploads) {
        this.jdbc = jdbc;
        this.props = props;
        this.uploads = uploads;
    }

    @Override
    public void run(ApplicationArguments args) {
        maintain();
    }

    @Scheduled(cron = "${source.maintenance.cron:0 20 2 * * *}")
    public void maintain() {
        try {
            alone("source-maintenance", () -> jdbc.execute("SELECT src_maintain(2, " + props.getRunRetention().toDays() + ", "
                    + props.getFingerprintRetention().toDays() + ")"));
        } catch (RuntimeException e) {
            log.error("Source maintenance failed", e);
        }
    }

    @Scheduled(fixedDelayString = "${source.upload.sweep-interval:60000}", initialDelay = 30_000)
    public void sweepUploads() {
        try {
            alone("source-upload-sweep", uploads::sweep);
        } catch (RuntimeException e) {
            log.warn("Upload sweep failed: {}", e.toString());
        }
    }

    /** 多副本时只由一个实例执行（评审 R8-P10）。 */
    private void alone(String job, Runnable task) {
        com.basira.sdk.data.ClusterLock.runAlone(jdbc.getDataSource(), job, task);
    }
}
