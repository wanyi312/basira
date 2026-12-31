package com.basira.data;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.data.config.DataProperties;
import com.basira.data.projection.EsIndex;
import com.basira.data.projection.HttpJson;
import com.basira.data.projection.Neo4jIndex;
import com.basira.data.projection.ProjectionQueue;
import com.basira.data.projection.Projector;
import com.basira.data.search.SearchService;
import com.basira.data.support.Geo;
import com.basira.data.support.OrgScope;
import com.basira.sdk.data.OrgAwareDataSource;
import com.basira.sdk.test.TestPostgres;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 投影（待确认问题第 40 项）：登记 → 后台写入 Elasticsearch / Neo4j（由本地 HTTP 桩模拟，记录请求）→ 检索命中再经 PostgreSQL
 * 行级安全读取。真实 ES、Neo4j 的验证在服务器上进行（见《第一期剩余工作计划》）。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProjectionTest {

    static final String DB = TestPostgres.createDatabase("proj");
    static final Instant T0 = Instant.parse("2026-12-01T00:00:00Z");

    final ObjectMapper json = new ObjectMapper();
    final JdbcTemplate admin = new JdbcTemplate(TestPostgres.adminDataSource(DB));
    final List<String[]> requests = Collections.synchronizedList(new ArrayList<>());
    volatile int bulkStatus = 200;
    volatile String searchHits = "[]";
    volatile String neo4jRows = "[]";
    HttpServer server;
    JdbcTemplate app;
    TransactionTemplate tx;
    OrgScope orgScope;
    ProjectionQueue queue;
    Projector projector;
    EsIndex es;
    Neo4jIndex neo4j;
    SearchService search;

    @BeforeAll
    void init() throws IOException {
        Flyway.configure().dataSource(TestPostgres.adminDataSource(DB)).locations("classpath:db/migration")
                .placeholders(Map.of("app_role", TestPostgres.APP_USER)).load().migrate();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", this::handle);
        server.start();
        String uri = "http://127.0.0.1:" + server.getAddress().getPort();

        var ds = new OrgAwareDataSource(TestPostgres.appDataSource(DB));
        app = new JdbcTemplate(ds);
        var tm = new DataSourceTransactionManager(ds);
        tx = new TransactionTemplate(tm);
        orgScope = new OrgScope("basira-data");
        DataProperties props = new DataProperties();
        props.getSearch().setEngine("elasticsearch");
        props.getGraph().setEngine("neo4j");
        queue = new ProjectionQueue(app, Clock.systemUTC(), props);
        es = new EsIndex(new HttpJson(uri, null, Duration.ofSeconds(5), json), app, "t");
        neo4j = new Neo4jIndex(new HttpJson(uri, null, Duration.ofSeconds(5), json), app, "neo4j");
        projector = new Projector(queue, es, neo4j, orgScope, tx, 50, 5);
        search = new SearchService(app, props);
        search.setEs(es);
        search.setSemantic(null, false, tm);

        asset("A1", "ORG-A", "Port of Tartus report", 34.9, 35.8);
        asset("A2", "ORG-A", "Date line asset east", 0.5, 179.5);
        asset("A3", "ORG-A", "Date line asset west", -0.5, -179.5);
        asset("B1", "ORG-B", "Other org secret", 10, 10);
        entity("E1", "ORG-A");
        entity("E2", "ORG-A");
        admin.update("""
                INSERT INTO gr_relation (id, org_id, source_entity_id, target_entity_id, type, ontology_version, tier, state, version,
                  created_at, updated_at) VALUES ('R1', 'ORG-A', 'E1', 'E2', 'OPERATES', 1, 'CANDIDATE', 'system_discovered', 1, ?, ?)""",
                Timestamp.from(T0), Timestamp.from(T0));
    }

    @AfterAll
    void stop() {
        server.stop(0);
    }

    @BeforeEach
    void reset() {
        requests.clear();
        bulkStatus = 200;
        admin.update("DELETE FROM da_projection_queue");
    }

    @Test
    void registeredObjectsAreWrittenToElasticsearchAndNeo4j() throws Exception {
        orgScope.run("ORG-A", () -> tx.executeWithoutResult(s -> {
            queue.asset("A1");
            queue.asset("A1");                       // 同一对象合并为一条
            queue.graphObject("entity", "E1");
            queue.graphObject("relation", "R1");
            queue.graphObject("assessment", "S1");   // 不投影
        }));
        assertThat(admin.queryForObject("SELECT count(*) FROM da_projection_queue", Integer.class)).isEqualTo(3);

        assertThat(projector.runOnce()).isEqualTo(3);
        assertThat(admin.queryForObject("SELECT count(*) FROM da_projection_queue", Integer.class)).isZero();

        // ES：先建索引（映射含阿拉伯语分析器），按素材删除再批量写入，文档带 org_id
        assertThat(paths()).contains("HEAD /t-segments", "PUT /t-segments", "POST /t-segments/_delete_by_query?refresh=true&conflicts=proceed",
                "POST /_bulk?refresh=wait_for");
        String mapping = body("PUT /t-segments");
        assertThat(mapping).contains("\"arabic\"").contains("\"org_id\":{\"type\":\"keyword\"}");
        String bulk = body("POST /_bulk?refresh=wait_for");
        assertThat(bulk).contains("\"_id\":\"asset:A1\"").contains("\"org_id\":\"ORG-A\"").contains("Port of Tartus")
                .contains("\"lat\":34.9").contains("\"lon\":35.8");

        // Neo4j：节点、关系写入
        List<String> cypher = new ArrayList<>();
        for (String[] r : requests) {
            if (r[0].equals("POST /db/neo4j/tx/commit")) {
                for (JsonNode st : json.readTree(r[1]).path("statements")) {
                    cypher.add(st.path("statement").asText());
                }
            }
        }
        assertThat(cypher).anyMatch(c -> c.startsWith("CREATE CONSTRAINT basira_entity_id"));
        assertThat(cypher).anyMatch(c -> c.startsWith("MERGE (e:Entity {id: $id}) SET e.org_id = $org"));
        assertThat(cypher).anyMatch(c -> c.contains("CREATE (s)-[r:REL {id: $id}]->(t)"));
    }

    @Test
    void failedProjectionIsRetriedLater() {
        bulkStatus = 503;
        orgScope.run("ORG-A", () -> tx.executeWithoutResult(s -> queue.asset("A1")));
        assertThat(projector.runOnce()).isZero();
        Map<String, Object> row = admin.queryForMap("SELECT attempts, last_error, next_attempt_at FROM da_projection_queue");
        assertThat(row.get("attempts")).isEqualTo(1);
        assertThat((String) row.get("last_error")).contains("503");
        assertThat(((Timestamp) row.get("next_attempt_at")).toInstant()).isAfter(Instant.now().plusSeconds(5));
        assertThat(projector.runOnce()).isZero();    // 未到重试时间，不会领取
    }

    @Test
    void rebuildRegistersEverything() {
        Integer n = tx.execute(s -> queue.rebuild("es"));
        assertThat(n).isEqualTo(4);
        assertThat(admin.queryForObject("SELECT count(*) FROM da_projection_queue WHERE org_id = 'ORG-B'", Integer.class)).isEqualTo(1);
        Integer n2 = tx.execute(s -> queue.rebuild("neo4j"));
        assertThat(n2).isEqualTo(3);
        assertThat(queue.backlog()).extracting(m -> m.get("target") + ":" + m.get("kind") + "=" + m.get("pending"))
                .containsExactly("es:asset=4", "neo4j:entity=2", "neo4j:relation=1");
    }

    @Test
    void searchHitsAreReadBackThroughRowLevelSecurity() throws Exception {
        // 索引里有其他组织的、已不存在的素材（例如投影滞后）：都不会返回
        searchHits = """
                [{"_score": 3.2, "_source": {"asset_id": "B1"}},
                 {"_score": 2.5, "_source": {"asset_id": "A1"}, "highlight": {"text": ["the &lt;b&gt; <em>Tartus</em> port"]}},
                 {"_score": 1.0, "_source": {"asset_id": "GONE"}}]""";
        Map<String, Object> r = com.basira.sdk.context.ContextHolder.callWith(
                com.basira.sdk.context.BasiraContext.service("basira-data", "ORG-A", java.util.Set.of(), null),
                () -> search.search(Map.of("q", "Tartus", "bbox", List.of(30, 30, 40, 40))));
        List<?> items = (List<?>) r.get("items");
        assertThat(items).hasSize(1);
        Map<?, ?> hit = (Map<?, ?>) items.get(0);
        assertThat(hit.get("asset_id")).isEqualTo("A1");
        assertThat(hit.get("snippet")).isEqualTo("the <b> Tartus port");

        JsonNode q = json.readTree(body("POST /t-segments/_search"));
        assertThat(q.path("query").path("bool").path("filter").get(0).path("terms").path("org_id").toString())
                .isEqualTo("[\"ORG-A\",\"PUBLIC\"]");
        assertThat(q.path("collapse").path("field").asText()).isEqualTo("asset_id");
        assertThat(q.toString()).contains("geo_bounding_box");
    }

    @Test
    void neo4jTraversalIsLimitedToVisibleOrganisations() throws Exception {
        neo4jRows = "[{\"row\": [\"R1\"]}, {\"row\": [\"R9\"]}]";
        var ids = orgScope.call("ORG-A", () -> neo4j.around(List.of("E1"), 2, List.of("ORG-A", "PUBLIC"), false, "TRUSTED",
                List.of("OPERATES"), 100));
        assertThat(ids).containsExactly("R1", "R9");
        JsonNode st = null;
        for (String[] r : requests) {
            if (r[0].equals("POST /db/neo4j/tx/commit") && r[1].contains("relationships(p)")) {
                st = json.readTree(r[1]).path("statements").get(0);
            }
        }
        assertThat(st).isNotNull();
        assertThat(st.path("statement").asText()).contains("[*1..3]").contains("x.org_id IN $orgs").contains("r.org_id IN $orgs");
        assertThat(st.path("parameters").path("orgs").toString()).isEqualTo("[\"ORG-A\",\"PUBLIC\"]");
        assertThat(st.path("parameters").path("tier").asText()).isEqualTo("TRUSTED");
    }

    @Test
    void bboxAcrossTheAntimeridianIsSplit() {
        List<Object> args = new ArrayList<>();
        String where = Geo.bbox("a", false, 170, -10, -170, 10, args);
        assertThat(where).isEqualTo("((a.lng BETWEEN ? AND ? AND a.lat BETWEEN ? AND ?) OR (a.lng BETWEEN ? AND ? AND a.lat BETWEEN ? AND ?))");
        List<String> ids = admin.queryForList("SELECT a.id FROM da_asset a WHERE " + where + " ORDER BY a.id", String.class, args.toArray());
        assertThat(ids).containsExactly("A2", "A3");
        args.clear();
        assertThat(Geo.bbox("", true, 10, 0, 20, 5, args)).isEqualTo("(geom && ST_MakeEnvelope(?, ?, ?, ?, 4326))");
        assertThat(args).containsExactly(10.0, 0.0, 20.0, 5.0);
        assertThat(Geo.valid(170, -10, -170, 10)).isTrue();
        assertThat(Geo.valid(0, 10, 1, -10)).isFalse();
    }

    // ---------------------------------------------------------------- 桩

    private void handle(HttpExchange ex) throws IOException {
        String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String key = ex.getRequestMethod() + " " + ex.getRequestURI();
        requests.add(new String[] {key, body});
        int status = 200;
        String out = "{}";
        if (key.equals("HEAD /t-segments")) {
            status = requests.stream().anyMatch(r -> r[0].equals("PUT /t-segments")) ? 200 : 404;
            out = null;
        } else if (key.startsWith("POST /_bulk")) {
            status = bulkStatus;
            out = status == 200 ? "{\"errors\": false}" : "{\"error\": \"unavailable\"}";
        } else if (key.equals("POST /t-segments/_search")) {
            out = "{\"hits\": {\"hits\": " + searchHits + "}}";
        } else if (key.startsWith("POST /db/neo4j/tx/commit")) {
            out = "{\"results\": [{\"columns\": [\"r.id\"], \"data\": " + neo4jRows + "}], \"errors\": []}";
        }
        if (out == null) {
            ex.sendResponseHeaders(status, -1);
        } else {
            byte[] b = out.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(status, b.length);
            ex.getResponseBody().write(b);
        }
        ex.close();
    }

    private List<String> paths() {
        return requests.stream().map(r -> r[0]).toList();
    }

    private String body(String key) {
        return requests.stream().filter(r -> r[0].equals(key)).reduce((a, b) -> b).map(r -> r[1]).orElseThrow();
    }

    private void asset(String id, String org, String title, double lat, double lng) {
        admin.update("""
                INSERT INTO da_asset (id, org_id, source_type, title, captured_at, ingested_at, blob_key, classification, lat, lng,
                  status, updated_at) VALUES (?, ?, 'UPLOAD', ?, ?, ?, ?, 'INTERNAL', ?, ?, 'STORED', ?)""",
                id, org, title, Timestamp.from(T0), Timestamp.from(T0), "raw/" + id, lat, lng, Timestamp.from(T0));
    }

    private void entity(String id, String org) {
        admin.update("""
                INSERT INTO gr_entity (id, org_id, type, ontology_version, label, origin, tier, state, version, created_at, updated_at)
                VALUES (?, ?, 'Vessel', 1, ?, 'MANUAL', 'CANDIDATE', 'active', 1, ?, ?)""",
                id, org, "Entity " + id, Timestamp.from(T0), Timestamp.from(T0));
    }
}
