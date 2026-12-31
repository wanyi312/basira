package com.basira.sdk.data;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 多副本时只让一个实例执行的定时任务（评审 R8-P10，运行环境实测 RT3-2）。
 *
 * <p>用 PostgreSQL 会话级咨询锁（{@code pg_try_advisory_lock}）：拿到锁的实例执行，其他实例本轮跳过。
 * 锁占用一个独立连接，任务本身照常使用自己的连接和事务；任务结束（包括抛出异常）时释放。
 * 实例崩溃时连接断开，锁随之释放，不会卡死。锁名在同一个数据库内唯一即可（每个服务有自己的库）。
 *
 * <p>只用于“同一时刻只需一个实例做”的任务（分区维护、锚点、归档、对账、清理、扫描）。
 * 按队列认领工作的任务（outbox、投影、作业调度）和处理本实例内存状态的任务不要用。
 */
public final class ClusterLock {

    private static final Logger log = LoggerFactory.getLogger(ClusterLock.class);

    private ClusterLock() {
    }

    /** @return 是否由本实例执行了任务（false：另一个实例正在执行，本轮跳过） */
    public static boolean runAlone(DataSource ds, String name, Runnable task) {
        try (Connection c = ds.getConnection()) {
            boolean autoCommit = c.getAutoCommit();
            c.setAutoCommit(true);
            try {
                if (!call(c, "SELECT pg_try_advisory_lock(hashtextextended(?, 0))", name)) {
                    log.debug("Job {} is running on another instance, skipped", name);
                    return false;
                }
                try {
                    task.run();
                    return true;
                } finally {
                    call(c, "SELECT pg_advisory_unlock(hashtextextended(?, 0))", name);
                }
            } finally {
                c.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Cluster lock " + name + " unavailable", e);
        }
    }

    private static boolean call(Connection c, String sql, String name) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, "basira-job:" + name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }
}
