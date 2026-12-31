package com.basira.data.support;

import com.basira.data.projection.EsIndex;
import com.basira.data.projection.Neo4jIndex;
import java.time.Clock;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 组织归档（消费 {@code iam.org.archived}）：该组织的数据只读（{@link Guard#write()} 拒绝写入），知识库资料停用，
 * 未处理的投影登记删除，Elasticsearch、Neo4j 中该组织的投影删除。数据库中的数据保留，可审计、可导出。
 */
public class OrgArchive {

    private static final Logger log = LoggerFactory.getLogger(OrgArchive.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrgScope orgScope;
    private final Clock clock;
    private final EsIndex es;
    private final Neo4jIndex neo4j;

    public OrgArchive(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, Clock clock, EsIndex es, Neo4jIndex neo4j) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.orgScope = orgScope;
        this.clock = clock;
        this.es = es;
        this.neo4j = neo4j;
    }

    /** 幂等：重复执行结果相同。 */
    public void archive(String orgId) {
        if (orgId == null || orgId.startsWith("PLATFORM") || orgId.equals("PUBLIC")) {
            throw new IllegalArgumentException("Organization cannot be archived: " + orgId);
        }
        orgScope.run(orgId, () -> tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO da_org_state (org_id, status, changed_at) VALUES (?, 'ARCHIVED', ?) ON CONFLICT (org_id) DO NOTHING""",
                    orgId, Sql.ts(clock.instant()));
            jdbc.update("DELETE FROM da_projection_queue WHERE org_id = ?", orgId);
            jdbc.update("""
                    UPDATE kb_document SET status = 'DISABLED', disabled_reason = 'organization archived', updated_at = ?,
                      version = version + 1 WHERE org_id = ? AND status = 'ACTIVE'""", Sql.ts(clock.instant()), orgId);
        }));
        Guard.archived(orgId);
        if (es != null) {
            es.deleteOrg(orgId);
        }
        if (neo4j != null) {
            neo4j.deleteOrg(orgId);
        }
        log.info("Organization {} archived: data is read-only, projections removed", orgId);
    }

    /** 启动时和每分钟刷新已归档组织（多实例：其他实例消费的事件也能生效）。 */
    public void refresh() {
        List<String> orgs = tx.execute(s -> jdbc.queryForList("SELECT org_id FROM da_org_state WHERE status = 'ARCHIVED'",
                String.class));
        Guard.setArchived(orgs == null ? Set.of() : new HashSet<>(orgs));
    }
}
