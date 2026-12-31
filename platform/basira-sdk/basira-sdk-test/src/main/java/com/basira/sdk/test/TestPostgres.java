package com.basira.sdk.test;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.postgresql.ds.PGSimpleDataSource;

/**
 * 测试用的内嵌 PostgreSQL（真实的 PostgreSQL 16 进程，不需要 Docker）。每个 JVM 启动一次，每个测试类可以建自己的库。
 * 行级安全只对非超级用户生效，所以提供 {@link #appDataSource(String)}，以普通账号连接。
 * 与生产环境相同，库和表的所有者是非超级用户 {@link #OWNER_USER}（迁移以它执行）：表开启 FORCE 行级安全后所有者也受约束，
 * 以所有者身份运行的 SECURITY DEFINER 函数也一样（2026-12-17 验证服务器上发现，超级用户执行迁移时测不出来）。
 */
public final class TestPostgres {

    private static EmbeddedPostgres pg;
    private static final AtomicInteger SEQ = new AtomicInteger();
    public static final String APP_USER = "basira_app";
    public static final String APP_PASSWORD = "app-secret";
    /** 表所有者（迁移账号）：非超级用户、无 BYPASSRLS，与生产相同。 */
    public static final String OWNER_USER = "basira_owner";
    public static final String OWNER_PASSWORD = "owner-secret";

    private TestPostgres() {
    }

    private static synchronized EmbeddedPostgres instance() {
        if (pg == null) {
            try {
                pg = EmbeddedPostgres.builder().start();
                try (Connection c = pg.getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
                    s.execute("CREATE ROLE " + APP_USER + " LOGIN PASSWORD '" + APP_PASSWORD + "' NOSUPERUSER NOBYPASSRLS");
                    s.execute("CREATE ROLE " + OWNER_USER + " LOGIN PASSWORD '" + OWNER_PASSWORD + "' NOSUPERUSER NOBYPASSRLS");
                }
                Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                    try {
                        pg.close();
                    } catch (IOException ignored) {
                        // JVM 退出时尽力关闭
                    }
                }));
            } catch (IOException | SQLException e) {
                throw new IllegalStateException("Cannot start embedded PostgreSQL", e);
            }
        }
        return pg;
    }

    /** 新建一个空库，返回库名。库的所有者是 {@link #OWNER_USER}，应用账号只获得表的读写权限，因此行级安全对它生效。 */
    public static String createDatabase(String prefix) {
        String name = (prefix + "_" + SEQ.incrementAndGet()).toLowerCase();
        try (Connection c = instance().getPostgresDatabase().getConnection(); Statement s = c.createStatement()) {
            s.execute("CREATE DATABASE " + name + " OWNER " + OWNER_USER);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        return name;
    }

    /** 超级用户连接（用于建表、授权，以及验证 RLS 之外的真实数据）。 */
    public static DataSource adminDataSource(String database) {
        return ds(database, "postgres", null);
    }

    /** 应用账号连接：非超级用户、非表所有者。 */
    public static DataSource appDataSource(String database) {
        return ds(database, APP_USER, APP_PASSWORD);
    }

    /** 在库中执行 SQL，并把 public 模式下所有表的读写权限授予应用账号。 */
    public static void execAsAdmin(String database, String sql) {
        try (Connection c = adminDataSource(database).getConnection(); Statement s = c.createStatement()) {
            s.execute(sql);
            s.execute("GRANT USAGE ON SCHEMA public TO " + APP_USER);
            s.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO " + APP_USER);
            s.execute("GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO " + APP_USER);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String jdbcUrl(String database) {
        return "jdbc:postgresql://localhost:" + instance().getPort() + "/" + database;
    }

    private static DataSource ds(String database, String user, String password) {
        PGSimpleDataSource ds = new PGSimpleDataSource();
        ds.setUrl(jdbcUrl(database));
        ds.setUser(user);
        if (password != null) {
            ds.setPassword(password);
        }
        return ds;
    }
}
