package com.basira.sdk.data;

import com.baomidou.mybatisplus.core.metadata.TableInfo;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.handler.TenantLineHandler;
import com.baomidou.mybatisplus.extension.plugins.inner.TenantLineInnerInterceptor;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.context.Orgs;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import java.sql.Connection;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.ParenthesedExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.update.Update;
import org.apache.ibatis.executor.Executor;
import org.apache.ibatis.executor.statement.StatementHandler;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.SqlCommandType;
import org.apache.ibatis.reflection.MetaObject;
import org.apache.ibatis.reflection.SystemMetaObject;
import org.apache.ibatis.session.ResultHandler;
import org.apache.ibatis.session.RowBounds;

/**
 * 组织数据隔离拦截器，在 MyBatis-Plus 多租户拦截器（负责 SQL 解析、JOIN、子查询、WITH 等各种语句形态）基础上，
 * 改变三处规则：
 * <ol>
 *   <li>查询公开可读的表时，条件为 {@code org_id IN (当前组织, 'PUBLIC')}，其他情况为 {@code org_id = 当前组织}；</li>
 *   <li>新增时，SQL 中显式给出的组织或实体上的组织与当前组织不一致时拒绝（MyBatis-Plus 原逻辑是直接放行）；</li>
 *   <li>代管只读会话拒绝写入；写 PUBLIC 数据要求服务身份并持有 {@code data.public:write}。</li>
 * </ol>
 * 没有上下文时，涉及隔离表的语句一律拒绝。PostgreSQL 行级安全作为兜底（见 {@link OrgAwareDataSource}、{@link OrgRls}）。
 */
public class OrgDataInnerInterceptor extends TenantLineInnerInterceptor {

    public static final String PUBLIC_WRITE_PERMISSION = "data.public:write";

    private static final ThreadLocal<Boolean> IN_SELECT = ThreadLocal.withInitial(() -> false);

    private final OrgTableRegistry registry;

    public OrgDataInnerInterceptor(OrgTableRegistry registry) {
        this.registry = registry;
        setTenantLineHandler(new TenantLineHandler() {
            @Override
            public Expression getTenantId() {
                return new StringValue(ContextHolder.require().orgId());
            }

            @Override
            public String getTenantIdColumn() {
                return OrgTableRegistry.ORG_COLUMN;
            }

            @Override
            public boolean ignoreTable(String tableName) {
                return OrgBypass.active() || !registry.isOrgScoped(tableName);
            }
        });
    }

    // ---- 查询 ----

    @Override
    public void beforeQuery(Executor executor, MappedStatement ms, Object parameter, RowBounds rowBounds,
                            ResultHandler resultHandler, BoundSql boundSql) {
        if (OrgBypass.active()) {
            return;
        }
        super.beforeQuery(executor, ms, parameter, rowBounds, resultHandler, boundSql);
    }

    @Override
    protected void processSelect(Select select, int index, String sql, Object obj) {
        boolean outer = IN_SELECT.get();
        IN_SELECT.set(true);
        try {
            super.processSelect(select, index, sql, obj);
        } finally {
            IN_SELECT.set(outer);
        }
    }

    @Override
    public Expression buildTableExpression(Table table, Expression where, String whereSegment) {
        if (getTenantLineHandler().ignoreTable(table.getName())) {
            return null;
        }
        String org = ContextHolder.require().orgId();
        Column column = getAliasColumn(table);
        boolean publicReadable = registry.policyOf(table.getName()).orElse(false);
        if (IN_SELECT.get() && publicReadable && !Orgs.PUBLIC.equals(org)) {
            return new InExpression(column,
                    new ParenthesedExpressionList<>(new StringValue(org), new StringValue(Orgs.PUBLIC)));
        }
        return new EqualsTo(column, new StringValue(org));
    }

    // ---- 写入 ----

    @Override
    public void beforePrepare(StatementHandler sh, Connection connection, Integer transactionTimeout) {
        if (OrgBypass.active()) {
            return;
        }
        super.beforePrepare(sh, connection, transactionTimeout);
    }

    @Override
    protected void processInsert(Insert insert, int index, String sql, Object obj) {
        if (getTenantLineHandler().ignoreTable(insert.getTable().getName())) {
            return;
        }
        checkWriteAllowed();
        String org = ContextHolder.require().orgId();
        List<Column> columns = insert.getColumns();
        int idx = indexOfOrgColumn(columns);
        if (idx < 0) {
            super.processInsert(insert, index, sql, obj);
            return;
        }
        // 显式给出了 org_id：字面量必须等于当前组织；占位符的值在 beforeUpdate 中按实体检查，行级安全兜底
        if (insert.getValues() == null) {
            throw new BasiraException(SdkErrors.CROSS_ORG_WRITE, Msg.of("sdk.org.insert_select_org_id"));
        }
        ExpressionList<?> values = insert.getValues().getExpressions();
        // 单行 VALUES 解析为一个值列表；多行解析为“值列表的列表”
        List<? extends ExpressionList<?>> rows = values.stream().allMatch(e -> e instanceof ExpressionList<?>)
                ? values.stream().map(e -> (ExpressionList<?>) e).toList()
                : List.of(values);
        for (ExpressionList<?> row : rows) {
            Object value = row.get(idx);
            if (value instanceof StringValue s && !org.equals(s.getValue())) {
                throw new BasiraException(SdkErrors.CROSS_ORG_WRITE);
            }
        }
    }

    @Override
    protected void processUpdate(Update update, int index, String sql, Object obj) {
        if (!getTenantLineHandler().ignoreTable(update.getTable().getName())) {
            checkWriteAllowed();
            if (indexOfOrgColumn(update.getUpdateSets().stream().flatMap(s -> s.getColumns().stream()).toList()) >= 0) {
                throw new BasiraException(SdkErrors.CROSS_ORG_WRITE, Msg.of("sdk.org.change_owner"));
            }
        }
        super.processUpdate(update, index, sql, obj);
    }

    @Override
    protected void processDelete(Delete delete, int index, String sql, Object obj) {
        if (!getTenantLineHandler().ignoreTable(delete.getTable().getName())) {
            checkWriteAllowed();
        }
        super.processDelete(delete, index, sql, obj);
    }

    /** 按实体新增、修改时，检查并填写实体上的组织字段。 */
    @Override
    public void beforeUpdate(Executor executor, MappedStatement ms, Object parameter) {
        if (OrgBypass.active() || parameter == null) {
            return;
        }
        SqlCommandType type = ms.getSqlCommandType();
        if (type != SqlCommandType.INSERT && type != SqlCommandType.UPDATE) {
            return;
        }
        forEachEntity(parameter, entity -> guardEntity(entity, type));
    }

    private void guardEntity(Object entity, SqlCommandType type) {
        TableInfo info = TableInfoHelper.getTableInfo(entity.getClass());
        if (info == null || !registry.isOrgScoped(info.getTableName())) {
            return;
        }
        String property = info.getFieldList().stream()
                .filter(f -> OrgTableRegistry.ORG_COLUMN.equalsIgnoreCase(f.getColumn()))
                .map(f -> f.getProperty()).findFirst()
                .orElseThrow(() -> new IllegalStateException(info.getTableName() + " is @OrgScoped but has no org_id field"));
        String org = ContextHolder.require().orgId();
        MetaObject meta = SystemMetaObject.forObject(entity);
        Object current = meta.getValue(property);
        if (current == null) {
            if (type == SqlCommandType.INSERT) {
                meta.setValue(property, org);
            }
        } else if (!Objects.equals(current, org)) {
            throw new BasiraException(SdkErrors.CROSS_ORG_WRITE);
        }
    }

    private static void forEachEntity(Object parameter, java.util.function.Consumer<Object> action) {
        if (parameter instanceof Map<?, ?> map) {
            // MyBatis 把参数包装在 Map 中（et、list、collection、param1…），同一个对象可能出现多次
            java.util.Set<Object> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            for (Object v : map.values()) {
                if (v instanceof Collection<?> c) {
                    c.forEach(e -> {
                        if (e != null && seen.add(e)) {
                            action.accept(e);
                        }
                    });
                } else if (v != null && !(v instanceof Map<?, ?>) && seen.add(v)) {
                    action.accept(v);
                }
            }
        } else if (parameter instanceof Collection<?> c) {
            c.forEach(e -> {
                if (e != null) {
                    action.accept(e);
                }
            });
        } else {
            action.accept(parameter);
        }
    }

    private static void checkWriteAllowed() {
        BasiraContext ctx = ContextHolder.require();
        if (ctx.isReadOnly()) {
            throw new BasiraException(SdkErrors.DELEGATION_READ_ONLY);
        }
        if (Orgs.PUBLIC.equals(ctx.orgId()) && !(ctx.isService() && ctx.hasPermission(PUBLIC_WRITE_PERMISSION))) {
            throw new BasiraException(SdkErrors.PUBLIC_WRITE_DENIED);
        }
    }

    private static int indexOfOrgColumn(List<Column> columns) {
        if (columns == null) {
            return -1;
        }
        for (int i = 0; i < columns.size(); i++) {
            if (OrgTableRegistry.ORG_COLUMN.equalsIgnoreCase(columns.get(i).getColumnName().replace("\"", ""))) {
                return i;
            }
        }
        return -1;
    }
}
