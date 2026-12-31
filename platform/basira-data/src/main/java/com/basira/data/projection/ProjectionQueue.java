package com.basira.data.projection;

import com.basira.data.config.DataProperties;
import com.basira.data.support.Sql;
import com.basira.sdk.context.ContextHolder;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 投影登记：在写入对象的同一事务、同一组织中登记，提交后由 {@link Projector} 处理。只登记已启用的目标
 * （{@code data.search.engine=elasticsearch}、{@code data.graph.engine=neo4j}），都未启用时什么也不做。
 */
public class ProjectionQueue {

    public record Item(long id, String orgId, String target, String kind, String refId, int attempts, int gen) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final boolean es;
    private final boolean neo4j;

    public ProjectionQueue(JdbcTemplate jdbc, Clock clock, DataProperties props) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.es = props.getSearch().isElasticsearch();
        this.neo4j = props.getGraph().isNeo4j();
    }

    public boolean esEnabled() {
        return es;
    }

    public boolean neo4jEnabled() {
        return neo4j;
    }

    /** 素材（及其转写段）需要重新写入检索索引。 */
    public void asset(String assetId) {
        if (es) {
            enqueue("es", "asset", assetId);
        }
    }

    /** 实体、关系需要重新写入图数据库。{@code type} 不是 entity / relation 时忽略。 */
    public void graphObject(String type, String id) {
        if (neo4j && ("entity".equals(type) || "relation".equals(type))) {
            enqueue("neo4j", type, id);
        }
    }

    private void enqueue(String target, String kind, String refId) {
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO da_projection_queue (org_id, target, kind, ref_id, next_attempt_at, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (target, kind, ref_id) DO UPDATE SET next_attempt_at = LEAST(da_projection_queue.next_attempt_at,
                  EXCLUDED.next_attempt_at), attempts = 0, gen = da_projection_queue.gen + 1""",
                ContextHolder.require().orgId(), target, kind, refId, Sql.ts(now), Sql.ts(now));
    }

    public List<Item> claim(int max, int leaseSeconds) {
        return jdbc.query("SELECT id, org_id, target, kind, ref_id, attempts, gen FROM da_projection_claim(?, ?, ?)",
                (rs, i) -> new Item(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getInt(6),
                        rs.getInt(7)),
                Sql.ts(clock.instant()), leaseSeconds, max);
    }

    /** 在登记所属组织的上下文中调用。 */
    public void done(Item it) {
        // 处理期间又重新登记（gen 变了）时保留，下一轮再处理
        int n = jdbc.update("DELETE FROM da_projection_queue WHERE id = ? AND gen = ?", it.id(), it.gen());
        if (n == 0) {
            jdbc.update("UPDATE da_projection_queue SET attempts = 0, next_attempt_at = ? WHERE id = ?", Sql.ts(clock.instant()), it.id());
        }
    }

    /** 在登记所属组织的上下文中调用：指数退避（10 秒起，最长 10 分钟）。 */
    public void failed(Item it, String error) {
        long delay = Math.min(600, 10L << Math.min(6, it.attempts()));
        jdbc.update("UPDATE da_projection_queue SET attempts = attempts + 1, next_attempt_at = ?, last_error = ? WHERE id = ? AND gen = ?",
                Sql.ts(clock.instant().plusSeconds(delay)), error.length() > 500 ? error.substring(0, 500) : error, it.id(), it.gen());
    }

    /** 全量重建：为全部对象登记。 */
    public int rebuild(String target) {
        return jdbc.queryForObject("SELECT da_projection_rebuild(?, ?)", Integer.class, target, Sql.ts(clock.instant()));
    }

    /** 未处理的登记数（管理台查看投影进度）。 */
    public List<java.util.Map<String, Object>> backlog() {
        return jdbc.query("SELECT target, kind, pending, max_attempts, oldest FROM da_projection_backlog()", (rs, i) -> {
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("target", rs.getString(1));
            m.put("kind", rs.getString(2));
            m.put("pending", rs.getLong(3));
            m.put("max_attempts", rs.getInt(4));
            m.put("oldest", Sql.iso(rs, "oldest"));
            return m;
        });
    }
}
