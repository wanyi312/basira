package com.basira.sdk.starter.migrate;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationStartedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.core.env.Environment;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

/**
 * 迁移由发布 Job 执行时（{@code spring.flyway.enabled=false}），服务启动后只校验数据库版本：
 * 库中已成功执行的最高版本低于本程序包内 {@code db/migration} 的最高版本时启动失败（说明 Job 没有执行或失败），
 * 避免新代码在旧表结构上运行。无法读取版本表时只记录警告。
 */
public class SchemaVersionCheck implements ApplicationListener<ApplicationStartedEvent> {

    private static final Logger log = LoggerFactory.getLogger(SchemaVersionCheck.class);
    private static final Pattern VERSION = Pattern.compile("V(\\d+)__.*\\.sql");

    @Override
    public void onApplicationEvent(ApplicationStartedEvent event) {
        Environment env = event.getApplicationContext().getEnvironment();
        if (env.getProperty("spring.flyway.enabled", Boolean.class, true)
                || !env.getProperty("basira.schema-check.enabled", Boolean.class, true)) {
            return;
        }
        long expected = expectedVersion();
        if (expected < 0) {
            return;
        }
        String url = env.getProperty("spring.flyway.url", env.getProperty("spring.datasource.url"));
        String user = env.getProperty("spring.flyway.user", env.getProperty("spring.datasource.username"));
        String password = env.getProperty("spring.flyway.password", env.getProperty("spring.datasource.password"));
        String table = env.getProperty("spring.flyway.table", "flyway_schema_history");
        long actual;
        try (Connection c = DriverManager.getConnection(url, user, password); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT max(CAST(version AS numeric)) FROM " + table
                     + " WHERE success AND version IS NOT NULL AND CAST(version AS numeric) < 1000")) {
            rs.next();
            actual = rs.getLong(1);
        } catch (Exception e) {
            log.warn("Schema version not checked: {}", e.toString());
            return;
        }
        if (actual < expected) {
            throw new IllegalStateException("Database schema version " + actual + " is older than " + expected
                    + " required by this build: run the migration job first");
        }
        log.info("Database schema version {} (required {})", actual, expected);
    }

    /** 主线迁移（db/migration，版本小于 1000；扩展迁移从 V1000 起，可选）的最高版本。 */
    static long expectedVersion() {
        long max = -1;
        try {
            for (Resource r : new PathMatchingResourcePatternResolver().getResources("classpath*:db/migration/V*__*.sql")) {
                Matcher m = VERSION.matcher(r.getFilename() == null ? "" : r.getFilename());
                if (m.matches()) {
                    long v = Long.parseLong(m.group(1));
                    if (v < 1000) {
                        max = Math.max(max, v);
                    }
                }
            }
        } catch (java.io.IOException e) {
            return -1;
        }
        return max;
    }
}
