package com.basira.data.ontology;

import com.basira.data.domain.DataErrors;
import com.basira.data.support.Sql;
import com.basira.sdk.core.error.BasiraException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 本体缓存：内存中保存当前版本；拉取到的版本写入 {@code da_ontology}，业务服务暂时不可用时用库中最新的版本。
 * 收到 {@code biz.ontology.published} 时拉取新版本。
 */
public class OntologyStore {

    private static final Logger log = LoggerFactory.getLogger(OntologyStore.class);

    private final JdbcTemplate jdbc;
    private final BizClient biz;
    private final ObjectMapper json;
    private final Clock clock;
    private final AtomicReference<Ontology> current = new AtomicReference<>();
    /**
     * 上次核对库中最新版本的时间（第 3 批实测第 28 项，R5-D-17）：发布事件只由消费组中的一个实例收到，
     * 收到的实例把新版本写入共享的 {@code da_ontology}；其他实例（另一个 data-api、data-projector）按此间隔看库，发现更新就加载。
     */
    private volatile Instant checkedAt = Instant.EPOCH;
    static final Duration CHECK_INTERVAL = Duration.ofSeconds(30);

    public OntologyStore(JdbcTemplate jdbc, BizClient biz, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.biz = biz;
        this.json = json;
        this.clock = clock;
    }

    /** 当前版本。没有可用的本体时，图谱写入被拒绝（不放行未经校验的数据）。 */
    public Ontology current() {
        Ontology o = current.get();
        if (o != null && clock.instant().isAfter(checkedAt.plus(CHECK_INTERVAL))) {
            o = newerFromDb(o);
        }
        if (o == null) {
            o = loadCached();
            if (o == null) {
                o = refresh(null);
            }
        }
        if (o == null) {
            throw new BasiraException(DataErrors.ONTOLOGY_UNAVAILABLE);
        }
        return o;
    }

    /** 从业务服务拉取指定版本（null 为最新）。失败时返回已有的版本。 */
    public Ontology refresh(Integer version) {
        try {
            Map<String, Object> body = biz.ontology(version);
            Ontology o = Ontology.parse(body);
            jdbc.update("""
                    INSERT INTO da_ontology (version, body, fetched_at) VALUES (?, ?, ?)
                    ON CONFLICT (version) DO UPDATE SET body = excluded.body, fetched_at = excluded.fetched_at""",
                    o.version(), Sql.jsonb(body), Sql.ts(clock.instant()));
            current.accumulateAndGet(o, (a, b) -> a == null || b.version() >= a.version() ? b : a);
            return current.get();
        } catch (RuntimeException e) {
            log.warn("Cannot fetch ontology {} from business service: {}", version == null ? "latest" : version, e.toString());
            return current.get();
        }
    }

    private Ontology newerFromDb(Ontology o) {
        checkedAt = clock.instant();
        try {
            Integer latest = jdbc.queryForObject("SELECT max(version) FROM da_ontology", Integer.class);
            if (latest == null || latest <= o.version()) {
                return o;
            }
            List<String> rows = jdbc.query("SELECT body::text FROM da_ontology WHERE version = ?", (rs, i) -> rs.getString(1), latest);
            Ontology n = Ontology.parse(json.readValue(rows.get(0), new TypeReference<Map<String, Object>>() { }));
            log.info("Ontology {} picked up from the shared table (was {})", n.version(), o.version());
            return current.accumulateAndGet(n, (a, b) -> a == null || b.version() >= a.version() ? b : a);
        } catch (Exception e) {
            log.warn("Cannot check the shared ontology table: {}", e.toString());
            return o;
        }
    }

    private Ontology loadCached() {
        List<String> rows = jdbc.query("SELECT body::text FROM da_ontology ORDER BY version DESC LIMIT 1",
                (rs, i) -> rs.getString(1));
        if (rows.isEmpty()) {
            return null;
        }
        try {
            Ontology o = Ontology.parse(json.readValue(rows.get(0), new TypeReference<Map<String, Object>>() { }));
            current.compareAndSet(null, o);
            return current.get();
        } catch (Exception e) {
            log.warn("Cached ontology is unreadable: {}", e.toString());
            return null;
        }
    }

    /** 测试和运维：清空内存中的版本。 */
    public void reset() {
        current.set(null);
    }
}
