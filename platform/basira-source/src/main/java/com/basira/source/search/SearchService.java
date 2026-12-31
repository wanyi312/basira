package com.basira.source.search;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.id.Ids;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.collect.AdapterRegistry;
import com.basira.source.collect.EgressFactory;
import com.basira.source.collect.EgressHttpClient;
import com.basira.source.collect.FetchRunner;
import com.basira.source.collect.SourceRecord;
import com.basira.source.collect.SourceRepository;
import com.basira.source.config.SourceProperties;
import com.basira.source.domain.SourceErrors;
import com.basira.source.support.OrgScope;
import com.basira.source.text.TextIngest;
import java.sql.Array;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 按需搜索（信源设计 3.1）：分析员用按需信源（如讯飞搜索）发起外部搜索，结果作为素材入库，<b>归发起组织</b>
 * （搜索词反映组织的关注方向，不能归 PUBLIC）。同步执行，单次最多 {@code source.search.max-results} 条。
 * <ul>
 *   <li>配额：每个组织每天、每人每小时的搜索次数；信源的每日调用上限同样生效。</li>
 *   <li>记录只有本组织可见；普通成员只看自己的记录。搜索词不写日志。</li>
 * </ul>
 */
public class SearchService {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    private final JdbcTemplate jdbc;
    private final SourceRepository repo;
    private final AdapterRegistry adapters;
    private final EgressFactory egress;
    private final FetchRunner runner;
    private final TextIngest text;
    private final OrgScope orgScope;
    private final Clock clock;
    private final SourceProperties.Search cfg;
    private final String classification;

    public SearchService(JdbcTemplate jdbc, SourceRepository repo, AdapterRegistry adapters, EgressFactory egress, FetchRunner runner,
                         TextIngest text, OrgScope orgScope, Clock clock, SourceProperties props) {
        this.jdbc = jdbc;
        this.repo = repo;
        this.adapters = adapters;
        this.egress = egress;
        this.runner = runner;
        this.text = text;
        this.orgScope = orgScope;
        this.clock = clock;
        this.cfg = props.getSearch();
        this.classification = props.getClassificationLevels().get(0);
    }

    /** 可用的按需信源（只含编号、名称、状态，不含配置）。 */
    public List<Map<String, Object>> sources() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (SourceRecord s : repo.enabled()) {
            if ("ON_DEMAND".equals(s.mode()) && adapters.find(s.adapter()).isPresent()) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", s.id());
                m.put("name", s.name());
                m.put("status", s.status());
                out.add(m);
            }
        }
        return out;
    }

    public Map<String, Object> search(BasiraContext ctx, String sourceId, String query, Integer limit) {
        String q = query == null ? "" : query.strip();
        if (q.isEmpty() || q.length() > 200 || q.chars().anyMatch(c -> c < 0x20)) {
            throw new BasiraException(SourceErrors.BAD_SEARCH, Msg.of("src.search.query"));
        }
        int n = limit == null ? 10 : limit;
        if (n < 1 || n > cfg.getMaxResults()) {
            throw new BasiraException(SourceErrors.BAD_SEARCH, Msg.of("src.search.limit", cfg.getMaxResults()));
        }
        SourceRecord s = pick(sourceId);
        SourceAdapter adapter = adapters.find(s.adapter()).orElseThrow();
        Instant now = clock.instant();
        String org = ctx.orgId();
        String id = Ids.next("SRCH");
        orgScope.run(org, () -> {
            Integer today = jdbc.queryForObject("SELECT count(*) FROM src_search_request WHERE org_id = ? AND created_at > ?",
                    Integer.class, org, Timestamp.from(now.minus(Duration.ofDays(1))));
            if (today != null && today >= cfg.getDailyPerOrg()) {
                throw new BasiraException(SourceErrors.SEARCH_QUOTA, Map.of("scope", "org", "limit", cfg.getDailyPerOrg()));
            }
            Integer hour = jdbc.queryForObject("SELECT count(*) FROM src_search_request WHERE requester_id = ? AND created_at > ?",
                    Integer.class, ctx.actorId(), Timestamp.from(now.minus(Duration.ofHours(1))));
            if (hour != null && hour >= cfg.getHourlyPerUser()) {
                throw new BasiraException(SourceErrors.SEARCH_QUOTA, Map.of("scope", "user", "limit", cfg.getHourlyPerUser()));
            }
            jdbc.update("""
                    INSERT INTO src_search_request (id, org_id, requester_id, source_id, query, status, created_at)
                    VALUES (?, ?, ?, ?, ?, 'RUNNING', ?)""", id, org, ctx.actorId(), s.id(), q, Timestamp.from(now));
        });
        if (s.dailyCallLimit() != null && repo.callsOn(s.id(), java.time.LocalDate.ofInstant(now, java.time.ZoneOffset.UTC))
                >= s.dailyCallLimit()) {
            finish(org, id, "FAILED", 0, 0, List.of(), "daily_call_limit");
            throw new BasiraException(SourceErrors.SEARCH_QUOTA, Map.of("scope", "source", "limit", s.dailyCallLimit()));
        }
        EgressHttpClient http = egress.forSource(s);
        List<Normalized.TextItem> items;
        try {
            items = adapter.search(runner.context(s, http), q, n);
        } catch (Exception e) {
            log.warn("Search on {} failed: {}", s.id(), e.getClass().getSimpleName());
            finish(org, id, "FAILED", 0, 0, List.of(), e.getClass().getSimpleName() + ": " + e.getMessage());
            throw new BasiraException(SourceErrors.SEARCH_FAILED, Map.of("search_id", id));
        } finally {
            repo.addCalls(s.id(), java.time.LocalDate.ofInstant(now, java.time.ZoneOffset.UTC), http.calls());
        }
        TextIngest.Origin origin = new TextIngest.Origin(org, s.id(), s.type(), s.reliability(), classification);
        Set<String> assets = new LinkedHashSet<>();
        int fresh = 0;
        try {
            for (Normalized.TextItem item : items.subList(0, Math.min(n, items.size()))) {
                TextIngest.Result r = orgScope.call(org, () -> text.ingestResult(origin, item));
                if (r.outcome() != TextIngest.Outcome.DUPLICATE) {
                    fresh++;
                }
                if (r.assetId() != null) {
                    assets.add(r.assetId());
                }
            }
        } catch (RuntimeException e) {
            finish(org, id, "FAILED", items.size(), fresh, new ArrayList<>(assets), "ingest: " + e.getClass().getSimpleName());
            throw e;
        }
        finish(org, id, "SUCCESS", items.size(), fresh, new ArrayList<>(assets), null);
        return get(ctx, id, true);
    }

    private SourceRecord pick(String sourceId) {
        if (sourceId == null || sourceId.isBlank()) {
            return repo.enabled().stream().filter(s -> "ON_DEMAND".equals(s.mode()) && adapters.find(s.adapter()).isPresent())
                    .findFirst().orElseThrow(() -> new BasiraException(SourceErrors.BAD_SEARCH, Msg.of("src.search.no_source")));
        }
        SourceRecord s = repo.find(sourceId).orElseThrow(() -> new BasiraException(SourceErrors.SOURCE_NOT_FOUND));
        if (!s.enabled() || !"ON_DEMAND".equals(s.mode()) || adapters.find(s.adapter()).isEmpty()) {
            throw new BasiraException(SourceErrors.BAD_SEARCH, Msg.of("src.search.source", s.id()));
        }
        return s;
    }

    private void finish(String org, String id, String status, int count, int fresh, List<String> assets, String error) {
        orgScope.run(org, () -> jdbc.update(con -> {
            var ps = con.prepareStatement("""
                    UPDATE src_search_request SET status = ?, result_count = ?, new_count = ?, asset_ids = ?, error = ?, finished_at = ?
                    WHERE id = ?""");
            Array arr = con.createArrayOf("varchar", assets.toArray());
            ps.setString(1, status);
            ps.setInt(2, count);
            ps.setInt(3, fresh);
            ps.setArray(4, arr);
            ps.setString(5, error == null ? null : error.substring(0, Math.min(500, error.length())));
            ps.setTimestamp(6, Timestamp.from(clock.instant()));
            ps.setString(7, id);
            return ps;
        }));
    }

    /** 一条搜索记录。看全组织的记录需要 {@code all}（组织管理员、审核员），否则只能看自己的。 */
    public Map<String, Object> get(BasiraContext ctx, String id, boolean all) {
        return orgScope.call(ctx.orgId(), () -> jdbc.query("SELECT * FROM src_search_request WHERE id = ?", rs -> {
            if (!rs.next() || (!all && !ctx.actorId().equals(rs.getString("requester_id")))) {
                throw new BasiraException(SourceErrors.SEARCH_NOT_FOUND);
            }
            return row(rs);
        }, id));
    }

    public List<Map<String, Object>> list(BasiraContext ctx, boolean all) {
        String sql = "SELECT * FROM src_search_request WHERE org_id = ?" + (all ? "" : " AND requester_id = ?")
                + " ORDER BY created_at DESC LIMIT 50";
        Object[] args = all ? new Object[] {ctx.orgId()} : new Object[] {ctx.orgId(), ctx.actorId()};
        return orgScope.call(ctx.orgId(), () -> jdbc.query(sql, (rs, i) -> row(rs), args));
    }

    private static Map<String, Object> row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getString("id"));
        m.put("source_id", rs.getString("source_id"));
        m.put("requester_id", rs.getString("requester_id"));
        m.put("query", rs.getString("query"));
        m.put("status", rs.getString("status"));
        m.put("result_count", rs.getObject("result_count"));
        m.put("new_count", rs.getObject("new_count"));
        Array a = rs.getArray("asset_ids");
        m.put("asset_ids", a == null ? List.of() : List.of((Object[]) a.getArray()));
        // 失败原因只给出类别，细节在服务日志里
        String err = rs.getString("error");
        m.put("error", err == null ? null : err.split(":", 2)[0]);
        m.put("created_at", rs.getTimestamp("created_at").toInstant().toString());
        Timestamp f = rs.getTimestamp("finished_at");
        m.put("finished_at", f == null ? null : f.toInstant().toString());
        return m;
    }
}
