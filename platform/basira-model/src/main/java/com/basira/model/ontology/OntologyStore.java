package com.basira.model.ontology;

import com.basira.model.domain.ModelErrors;
import com.basira.model.support.Sql;
import com.basira.sdk.core.error.BasiraException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/** 本体缓存（与数据/知识服务相同的做法）：内存中保存当前版本，拉取到的版本写入 {@code me_ontology}。 */
public class OntologyStore {

    private static final Logger log = LoggerFactory.getLogger(OntologyStore.class);

    private final JdbcTemplate jdbc;
    private final BizClient biz;
    private final ObjectMapper json;
    private final Clock clock;
    private final AtomicReference<OntologyView> current = new AtomicReference<>();
    private final Map<Integer, OntologyView> byVersion = new ConcurrentHashMap<>();

    public OntologyStore(JdbcTemplate jdbc, BizClient biz, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.biz = biz;
        this.json = json;
        this.clock = clock;
    }

    public OntologyView current() {
        OntologyView o = current.get();
        if (o == null) {
            o = loadCached(null);
            if (o == null) {
                o = refresh(null);
            }
        }
        if (o == null) {
            throw new BasiraException(ModelErrors.DEPENDENCY);
        }
        return o;
    }

    /** 指定版本（作业创建时记录的版本，保证同一作业的各步骤用同一版本）。 */
    public OntologyView version(int v) {
        OntologyView o = byVersion.get(v);
        if (o == null) {
            o = loadCached(v);
        }
        if (o == null) {
            o = refresh(v);
            o = o != null && o.version() == v ? o : null;
        }
        if (o == null) {
            throw new BasiraException(ModelErrors.DEPENDENCY);
        }
        return o;
    }

    public OntologyView refresh(Integer version) {
        try {
            Map<String, Object> body = biz.ontology(version);
            OntologyView o = OntologyView.parse(body);
            jdbc.update("""
                    INSERT INTO me_ontology (version, body, fetched_at) VALUES (?, ?, ?)
                    ON CONFLICT (version) DO UPDATE SET body = excluded.body, fetched_at = excluded.fetched_at""",
                    o.version(), Sql.jsonb(body), Sql.ts(clock.instant()));
            byVersion.put(o.version(), o);
            if (version == null || current.get() == null || o.version() >= current.get().version()) {
                current.accumulateAndGet(o, (a, b) -> a == null || b.version() >= a.version() ? b : a);
            }
            return o;
        } catch (RuntimeException e) {
            log.warn("Cannot fetch ontology {} from business service: {}", version == null ? "latest" : version, e.toString());
            return version == null ? current.get() : null;
        }
    }

    private OntologyView loadCached(Integer version) {
        List<String> rows = version == null
                ? jdbc.query("SELECT body::text FROM me_ontology ORDER BY version DESC LIMIT 1", (rs, i) -> rs.getString(1))
                : jdbc.query("SELECT body::text FROM me_ontology WHERE version = ?", (rs, i) -> rs.getString(1), version);
        if (rows.isEmpty()) {
            return null;
        }
        try {
            OntologyView o = OntologyView.parse(json.readValue(rows.get(0), new TypeReference<Map<String, Object>>() { }));
            byVersion.put(o.version(), o);
            if (version == null) {
                current.compareAndSet(null, o);
            }
            return o;
        } catch (Exception e) {
            log.warn("Cached ontology is unreadable: {}", e.toString());
            return null;
        }
    }

    public void reset() {
        current.set(null);
        byVersion.clear();
    }
}
