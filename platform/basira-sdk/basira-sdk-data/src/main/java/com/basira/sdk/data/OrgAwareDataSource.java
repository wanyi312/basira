package com.basira.sdk.data;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import javax.sql.DataSource;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * 每次取连接时，把当前组织写入 PostgreSQL 会话变量 {@code app.org_id}，供行级安全策略使用。
 * 没有上下文时写入空字符串，策略比较结果为假，查不到任何隔离表的数据（fail closed）。
 * 在 {@link CrossOrgAccess} 方法内取得的连接，{@code app.cross_org = on}。
 * <p>
 * 使用会话级（而不是事务级）变量：连接池中的连接每次被取出都会重新设置，不会沿用上一个请求的组织。
 */
public class OrgAwareDataSource extends DelegatingDataSource {

    private static final String SQL = "SELECT set_config('app.org_id', ?, false), set_config('app.cross_org', ?, false)";

    public OrgAwareDataSource(DataSource target) {
        super(target);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return bind(super.getConnection());
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return bind(super.getConnection(username, password));
    }

    private static Connection bind(Connection c) throws SQLException {
        String org = ContextHolder.current().map(BasiraContext::orgId).orElse("");
        try (PreparedStatement ps = c.prepareStatement(SQL)) {
            ps.setString(1, org);
            ps.setString(2, OrgBypass.active() ? "on" : "off");
            ps.execute();
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        return c;
    }
}
