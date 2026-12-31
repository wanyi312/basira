package com.basira.data.projection;

import com.basira.data.support.OrgScope;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 处理投影登记：每条在所属组织的上下文中读取 PostgreSQL 的当前状态，写入 Elasticsearch 或 Neo4j；成功后删除登记，失败按退避重试。
 * 多实例同时运行是安全的（领取时加租约）。
 */
public class Projector {

    private static final Logger log = LoggerFactory.getLogger(Projector.class);
    private static final int LEASE_SECONDS = 120;

    private final ProjectionQueue queue;
    private final EsIndex es;
    private final Neo4jIndex neo4j;
    private final OrgScope orgScope;
    private final TransactionTemplate tx;
    private final int batch;
    private final int maxAttempts;

    public Projector(ProjectionQueue queue, EsIndex es, Neo4jIndex neo4j, OrgScope orgScope, TransactionTemplate tx, int batch,
                     int maxAttempts) {
        this.queue = queue;
        this.es = es;
        this.neo4j = neo4j;
        this.orgScope = orgScope;
        this.tx = tx;
        this.batch = batch;
        this.maxAttempts = maxAttempts;
    }

    /** @return 成功处理的条数 */
    public int runOnce() {
        List<ProjectionQueue.Item> items = queue.claim(batch, LEASE_SECONDS);
        int ok = 0;
        for (ProjectionQueue.Item it : items) {
            try {
                orgScope.run(it.orgId(), () -> tx.executeWithoutResult(s -> apply(it)));
                orgScope.run(it.orgId(), () -> tx.executeWithoutResult(s -> queue.done(it)));
                ok++;
            } catch (RuntimeException e) {
                if (it.attempts() + 1 >= maxAttempts) {
                    log.error("Projection {} {} {} failed {} times: {}", it.target(), it.kind(), it.refId(), it.attempts() + 1, e.toString());
                } else {
                    log.warn("Projection {} {} {} failed: {}", it.target(), it.kind(), it.refId(), e.toString());
                }
                try {
                    orgScope.run(it.orgId(), () -> tx.executeWithoutResult(s -> queue.failed(it, e.toString())));
                } catch (RuntimeException ignored) {
                    // 租约到期后重新领取
                }
            }
        }
        return ok;
    }

    private void apply(ProjectionQueue.Item it) {
        switch (it.target() + ":" + it.kind()) {
            case "es:asset" -> {
                if (es == null) {
                    throw new IllegalStateException("Elasticsearch is not configured");
                }
                es.reindexAsset(it.refId());
            }
            case "neo4j:entity" -> requireNeo4j().projectEntity(it.refId());
            case "neo4j:relation" -> requireNeo4j().projectRelation(it.refId());
            default -> throw new IllegalStateException("Unknown projection " + it.target() + ":" + it.kind());
        }
    }

    private Neo4jIndex requireNeo4j() {
        if (neo4j == null) {
            throw new IllegalStateException("Neo4j is not configured");
        }
        return neo4j;
    }
}
