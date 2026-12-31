package com.basira.sdk.starter.migrate;

import java.util.Map;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;

/**
 * 只执行数据库迁移的入口，由发布时的 Job（Helm pre-install / pre-upgrade 钩子）运行，服务本身启动时不再迁移：
 * {@code java -cp @/app/jib-classpath-file com.basira.sdk.starter.migrate.MigrateMain}。
 * 读取服务自己的 application.yml（迁移地址、表所有者账号、占位符、位置都和原来一样），只加载 Flyway，
 * 不连接 Kafka、Redis，不启动 Web。迁移失败时退出码非 0，升级随之中止。
 */
@SpringBootConfiguration
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class})
public class MigrateMain {

    private static final Logger log = LoggerFactory.getLogger(MigrateMain.class);

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(MigrateMain.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        app.setDefaultProperties(Map.of("spring.main.banner-mode", "off"));
        String[] forced = new String[args.length + 1];
        System.arraycopy(args, 0, forced, 0, args.length);
        forced[args.length] = "--spring.flyway.enabled=true";
        int code = 0;
        try (var ctx = app.run(forced)) {
            Flyway flyway = ctx.getBean(Flyway.class);
            var current = flyway.info().current();
            log.info("Migration finished: schema version {}, {} pending",
                    current == null ? "none" : current.getVersion(), flyway.info().pending().length);
        } catch (RuntimeException e) {
            log.error("Migration failed", e);
            code = 1;
        }
        System.exit(code);
    }
}
