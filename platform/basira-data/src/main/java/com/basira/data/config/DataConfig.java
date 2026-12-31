package com.basira.data.config;

import com.basira.data.asset.AssetService;
import com.basira.data.blob.BlobStore;
import com.basira.data.blob.S3BlobStore;
import com.basira.data.event.EventIntake;
import com.basira.data.graph.AssessmentService;
import com.basira.data.graph.GraphQuery;
import com.basira.data.graph.GraphRows;
import com.basira.data.graph.GraphService;
import com.basira.data.graph.PropertyValues;
import com.basira.data.machine.MachineService;
import com.basira.data.ontology.BizClient;
import com.basira.data.ontology.OntologyStore;
import com.basira.data.search.SearchService;
import com.basira.data.support.Guard;
import com.basira.data.support.Maintenance;
import com.basira.data.support.OrgScope;
import com.basira.data.track.TrackStore;
import com.basira.sdk.event.EventPublisher;
import com.basira.sdk.event.IdempotentConsumer;
import com.basira.sdk.iamclient.ServiceTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Configuration(proxyBeanMethods = false)
public class DataConfig {

    @Bean
    @ConditionalOnMissingBean
    BlobStore blobStore(DataProperties props, Clock clock) {
        DataProperties.Blob b = props.getBlob();
        return new S3BlobStore(b.getEndpoint(), b.getPublicEndpoint(), b.getBucket(), b.getRegion(), b.getAccessKey(),
                b.getSecretKey(), clock);
    }

    /** 消费航迹批次时写入 PUBLIC 数据，需要 data.public:write（事件来源在 EventIntake 中核对）。 */
    @Bean
    @Primary
    IdempotentConsumer dataIdempotentConsumer(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock,
                                              @Value("${basira.service-name}") String serviceName) {
        return new IdempotentConsumer(jdbc, tx, serviceName, Set.of(Guard.PUBLIC_WRITE, "data.raw:write"), clock);
    }

    // ---------------------------------------------------------------- 投影（Elasticsearch、Neo4j，待确认问题第 40 项）

    @Bean
    com.basira.data.projection.ProjectionQueue projectionQueue(JdbcTemplate jdbc, Clock clock, DataProperties props) {
        return new com.basira.data.projection.ProjectionQueue(jdbc, clock, props);
    }

    /** 未启用的目标为 null。 */
    record Projections(com.basira.data.projection.EsIndex es, com.basira.data.projection.Neo4jIndex neo4j) {
    }

    @Bean
    Projections projections(JdbcTemplate jdbc, DataProperties props, ObjectMapper json) {
        var s = props.getSearch();
        var g = props.getGraph();
        return new Projections(
                s.isElasticsearch() ? new com.basira.data.projection.EsIndex(new com.basira.data.projection.HttpJson(s.getEsUri(),
                        s.getEsCredentialsFile(), s.getTimeout(), json), jdbc, s.getIndexPrefix()) : null,
                g.isNeo4j() ? new com.basira.data.projection.Neo4jIndex(new com.basira.data.projection.HttpJson(g.getNeo4jUri(),
                        g.getCredentialsFile(), g.getTimeout(), json), jdbc, g.getDatabase()) : null);
    }

    @Bean
    com.basira.data.projection.Projector projector(com.basira.data.projection.ProjectionQueue queue, Projections p, OrgScope orgScope,
                                                   TransactionTemplate tx, DataProperties props) {
        return new com.basira.data.projection.Projector(queue, p.es(), p.neo4j(), orgScope, tx, props.getProjection().getBatch(),
                props.getProjection().getMaxAttempts());
    }

    @Bean
    AssetService assetService(JdbcTemplate jdbc, PlatformTransactionManager tm, BlobStore blobs, EventPublisher events,
                              OrgScope orgScope, Clock clock, DataProperties props,
                              com.basira.data.projection.ProjectionQueue projection) {
        AssetService s = new AssetService(jdbc, tm, blobs, events, orgScope, clock, props);
        s.setProjection(projection);
        return s;
    }

    @Bean
    TrackStore trackStore(JdbcTemplate jdbc, Clock clock, DataProperties props) {
        return new TrackStore(jdbc, clock, props);
    }

    @Bean
    MachineService machineService(JdbcTemplate jdbc, EventPublisher events, Clock clock,
                                  com.basira.data.projection.ProjectionQueue projection, GraphService graph, GraphRows graphRows,
                                  OntologyStore ontology) {
        MachineService s = new MachineService(jdbc, events, clock);
        s.setProjection(projection);
        s.setGraph(graph, graphRows, ontology);
        return s;
    }

    @Bean
    BizClient bizClient(DataProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        return new BizClient(props.getBizUri(), tokens, json);
    }

    @Bean
    OntologyStore ontologyStore(JdbcTemplate jdbc, BizClient biz, ObjectMapper json, Clock clock) {
        return new OntologyStore(jdbc, biz, json, clock);
    }

    @Bean
    GraphRows graphRows(JdbcTemplate jdbc, EventPublisher events, Clock clock, @Value("${basira.service-name}") String serviceName,
                        com.basira.data.projection.ProjectionQueue projection) {
        GraphRows r = new GraphRows(jdbc, events, clock, serviceName);
        r.setProjection(projection);
        return r;
    }

    @Bean
    PropertyValues propertyValues(JdbcTemplate jdbc, Clock clock) {
        return new PropertyValues(jdbc, clock);
    }

    @Bean
    GraphService graphService(JdbcTemplate jdbc, GraphRows rows, OntologyStore ontology, EventPublisher events, Clock clock,
                              PropertyValues props) {
        return new GraphService(jdbc, rows, ontology, events, clock, props);
    }

    @Bean
    com.basira.data.geo.Gazetteer gazetteer(JdbcTemplate jdbc, org.springframework.transaction.support.TransactionTemplate tx, Clock clock,
                                            GraphService graph) {
        com.basira.data.geo.Gazetteer g = new com.basira.data.geo.Gazetteer(jdbc, tx, clock);
        graph.setGazetteer(g);
        return g;
    }

    @Bean
    com.basira.data.geo.GeoAutoFill geoAutoFill(JdbcTemplate jdbc, com.basira.data.geo.Gazetteer gazetteer, GraphService graph,
                                               OntologyStore ontology, OrgScope orgScope) {
        return new com.basira.data.geo.GeoAutoFill(jdbc, gazetteer, graph, ontology, orgScope);
    }

    @Bean
    AssessmentService assessmentService(JdbcTemplate jdbc, GraphRows rows, Clock clock, OrgScope orgScope,
                                        TransactionTemplate tx, GraphService graph) {
        AssessmentService a = new AssessmentService(jdbc, rows, clock, orgScope, tx);
        a.setGraph(graph);
        return a;
    }

    @Bean
    com.basira.data.graph.FusionQueries fusionQueries(JdbcTemplate jdbc, GraphQuery query) {
        return new com.basira.data.graph.FusionQueries(jdbc, query);
    }

    @Bean
    com.basira.data.graph.Correlations correlations(JdbcTemplate jdbc, java.time.Clock clock) {
        return new com.basira.data.graph.Correlations(jdbc, clock);
    }

    @Bean
    GraphQuery graphQuery(JdbcTemplate jdbc, GraphRows rows, OntologyStore ontology, DataProperties props, Projections p) {
        GraphQuery q = new GraphQuery(jdbc, rows, ontology, props);
        q.setNeo4j(p.neo4j());
        return q;
    }

    @Bean
    SearchService searchService(JdbcTemplate jdbc, DataProperties props, Projections p, ServiceTokenProvider tokens, ObjectMapper json,
                                PlatformTransactionManager tm) {
        SearchService s = new SearchService(jdbc, props);
        s.setEs(p.es());
        s.setSemantic(new com.basira.data.search.ModelClient(props.getEmbedding().getModelUri(), tokens, json,
                props.getEmbedding().getTimeout()), props.getExt().isPgvector(), tm);
        return s;
    }

    @Bean
    com.basira.data.kb.KnowledgeService knowledgeService(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, Clock clock,
                                                         DataProperties props, ServiceTokenProvider tokens, ObjectMapper json) {
        com.basira.data.kb.KnowledgeService kb = new com.basira.data.kb.KnowledgeService(jdbc, tx, orgScope, clock);
        kb.setClassificationLevels(props.getClassificationLevels());
        kb.setModel(new com.basira.data.search.ModelClient(props.getEmbedding().getModelUri(), tokens, json,
                props.getEmbedding().getTimeout()), props.getExt().isPgvector());
        return kb;
    }

    @Bean
    com.basira.data.support.OrgArchive orgArchive(JdbcTemplate jdbc, TransactionTemplate tx, OrgScope orgScope, Clock clock,
                                                  Projections p) {
        return new com.basira.data.support.OrgArchive(jdbc, tx, orgScope, clock, p.es(), p.neo4j());
    }

    @Bean
    EventIntake eventIntake(IdempotentConsumer consumer, TrackStore tracks, OntologyStore ontology, ObjectMapper json,
                            com.basira.data.kb.KnowledgeService kb, BizClient biz, com.basira.data.support.OrgArchive orgArchive,
                            OrgScope orgScope, AssetService assets) {
        EventIntake e = new EventIntake(consumer, tracks, ontology, json);
        e.setKnowledge(kb, biz, orgArchive, orgScope);
        e.setAssets(assets);
        return e;
    }

    @Bean
    Maintenance maintenance(AssetService assets, TrackStore tracks, OntologyStore ontology, AssessmentService assessments,
                            DataProperties props, com.basira.data.projection.Projector projector,
                            com.basira.data.kb.KnowledgeService kb, com.basira.data.support.OrgArchive orgArchive,
                            JdbcTemplate jdbc) {
        Maintenance m = new Maintenance(assets, tracks, ontology, assessments, props, jdbc.getDataSource());
        m.setKnowledge(kb, orgArchive);
        m.setProjector(props.getProjection().isEnabled() ? projector : null);
        return m;
    }

    @Bean
    com.basira.data.geo.GeoLayerService geoLayerService(JdbcTemplate jdbc, DataProperties props, java.time.Clock clock) {
        return new com.basira.data.geo.GeoLayerService(jdbc, props.getExt().isH3(), clock);
    }
}
