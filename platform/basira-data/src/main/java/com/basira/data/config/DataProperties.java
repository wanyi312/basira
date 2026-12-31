package com.basira.data.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "data")
public class DataProperties {

    /** 密级档，从低到高（与信源服务一致；待移入公共 SDK）。 */
    private List<String> classificationLevels = new ArrayList<>(List.of("UNCLASSIFIED", "INTERNAL", "CONFIDENTIAL", "SECRET"));
    private String bizUri = "http://basira-biz:8082";
    /** 消费 Kafka 事件（航迹批次、本体发布）。测试中关闭。 */
    private boolean kafkaEnabled = true;
    private final Blob blob = new Blob();
    private final Upload upload = new Upload();
    private final Track track = new Track();
    private final Query query = new Query();
    private final Assessment assessment = new Assessment();
    private final Ext ext = new Ext();
    private final Search search = new Search();
    private final GraphIndex graph = new GraphIndex();
    private final Projection projection = new Projection();
    private final Embedding embedding = new Embedding();
    private final Kb kb = new Kb();

    public static class Blob {
        private String endpoint = "http://minio:9000";
        /** 写进预签名地址的地址；为空时与 endpoint 相同。 */
        private String publicEndpoint;
        private String bucket = "basira-raw";
        private String region = "us-east-1";
        private String accessKey;
        private String secretKey;
        private Duration downloadTtl = Duration.ofMinutes(5);

        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String v) { endpoint = v; }
        public String getPublicEndpoint() { return publicEndpoint; }
        public void setPublicEndpoint(String v) { publicEndpoint = v; }
        public String getBucket() { return bucket; }
        public void setBucket(String v) { bucket = v; }
        public String getRegion() { return region; }
        public void setRegion(String v) { region = v; }
        public String getAccessKey() { return accessKey; }
        public void setAccessKey(String v) { accessKey = v; }
        public String getSecretKey() { return secretKey; }
        public void setSecretKey(String v) { secretKey = v; }
        public Duration getDownloadTtl() { return downloadTtl; }
        public void setDownloadTtl(Duration v) { downloadTtl = v; }
    }

    public static class Upload {
        private Duration defaultTtl = Duration.ofMinutes(15);
        private Duration maxTtl = Duration.ofHours(2);
        /** 上传地址过期后再等多久判定为过期（给正在进行的完成确认留时间）。 */
        private Duration expiryGrace = Duration.ofMinutes(10);
        private long sweepInterval = 60_000;

        public Duration getDefaultTtl() { return defaultTtl; }
        public void setDefaultTtl(Duration v) { defaultTtl = v; }
        public Duration getMaxTtl() { return maxTtl; }
        public void setMaxTtl(Duration v) { maxTtl = v; }
        public Duration getExpiryGrace() { return expiryGrace; }
        public void setExpiryGrace(Duration v) { expiryGrace = v; }
        public long getSweepInterval() { return sweepInterval; }
        public void setSweepInterval(long v) { sweepInterval = v; }
    }

    public static class Track {
        private int retentionDays = 90;
        private int maxBatch = 5000;
        private Duration maxQueryWindow = Duration.ofHours(24);

        public int getRetentionDays() { return retentionDays; }
        public void setRetentionDays(int v) { retentionDays = v; }
        public int getMaxBatch() { return maxBatch; }
        public void setMaxBatch(int v) { maxBatch = v; }
        public Duration getMaxQueryWindow() { return maxQueryWindow; }
        public void setMaxQueryWindow(Duration v) { maxQueryWindow = v; }
    }

    /** 数据库扩展（待确认问题第 40 项）：部署时安装后打开，迁移脚本在 {@code db/ext}。 */
    public static class Ext {
        private boolean postgis;
        private boolean pgvector;
        /** h3-pg 扩展（地理栅格图层的格子中心、边界、范围查询）。 */
        private boolean h3;
        /** pgvector 列的维度（与向量模型一致，第 19 项：1024）。 */
        private int vectorDims = 1024;

        public boolean isPostgis() { return postgis; }
        public void setPostgis(boolean v) { postgis = v; }
        public boolean isPgvector() { return pgvector; }
        public void setPgvector(boolean v) { pgvector = v; }
        public boolean isH3() { return h3; }
        public void setH3(boolean v) { h3 = v; }
        public int getVectorDims() { return vectorDims; }
        public void setVectorDims(int v) { vectorDims = v; }
    }

    /** 检索：{@code postgres}（子串匹配，测试和未部署 ES 时）或 {@code elasticsearch}。 */
    public static class Search {
        private String engine = "postgres";
        private String esUri = "http://elasticsearch:9200";
        private String indexPrefix = "basira";
        /** 凭据文件：一行 {@code 用户名:密码}（Basic）或 {@code ApiKey xxx}。 */
        private String esCredentialsFile;
        private Duration timeout = Duration.ofSeconds(5);

        public boolean isElasticsearch() { return "elasticsearch".equalsIgnoreCase(engine); }
        public String getEngine() { return engine; }
        public void setEngine(String v) { engine = v; }
        public String getEsUri() { return esUri; }
        public void setEsUri(String v) { esUri = v; }
        public String getIndexPrefix() { return indexPrefix; }
        public void setIndexPrefix(String v) { indexPrefix = v; }
        public String getEsCredentialsFile() { return esCredentialsFile; }
        public void setEsCredentialsFile(String v) { esCredentialsFile = v; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration v) { timeout = v; }
    }

    /** 图遍历：{@code postgres}（逐层查询）或 {@code neo4j}。 */
    public static class GraphIndex {
        private String engine = "postgres";
        private String neo4jUri = "http://neo4j:7474";
        private String database = "neo4j";
        /** 凭据文件：一行 {@code 用户名:密码}。 */
        private String credentialsFile;
        private Duration timeout = Duration.ofSeconds(10);

        public boolean isNeo4j() { return "neo4j".equalsIgnoreCase(engine); }
        public String getEngine() { return engine; }
        public void setEngine(String v) { engine = v; }
        public String getNeo4jUri() { return neo4jUri; }
        public void setNeo4jUri(String v) { neo4jUri = v; }
        public String getDatabase() { return database; }
        public void setDatabase(String v) { database = v; }
        public String getCredentialsFile() { return credentialsFile; }
        public void setCredentialsFile(String v) { credentialsFile = v; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration v) { timeout = v; }
    }

    /** 投影队列（写入 ES、Neo4j）。 */
    public static class Projection {
        private boolean enabled = true;
        private int batch = 200;
        private long interval = 2000;
        private int maxAttempts = 20;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { enabled = v; }
        public int getBatch() { return batch; }
        public void setBatch(int v) { batch = v; }
        public long getInterval() { return interval; }
        public void setInterval(long v) { interval = v; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int v) { maxAttempts = v; }
    }

    /** 语义检索的查询向量：调用模型引擎服务 {@code /v1/embed}。 */
    public static class Kb {
        /** 后台为知识库段落生成向量（需要模型引擎的向量能力）。 */
        private boolean embed = true;

        public boolean isEmbed() { return embed; }
        public void setEmbed(boolean v) { embed = v; }
    }

    public static class Embedding {
        private String modelUri = "http://basira-model:8085";
        private Duration timeout = Duration.ofSeconds(10);

        public String getModelUri() { return modelUri; }
        public void setModelUri(String v) { modelUri = v; }
        public Duration getTimeout() { return timeout; }
        public void setTimeout(Duration v) { timeout = v; }
    }

    public static class Assessment {
        /** 到期前多久提醒作者（待确认问题第 10 项：7 天）。 */
        private Duration remindAhead = Duration.ofDays(7);

        public Duration getRemindAhead() { return remindAhead; }
        public void setRemindAhead(Duration v) { remindAhead = v; }
        /** 证据作废后的宽限期：重新处理后新结果的融合在这段时间内补回证据，之后才判断依据变化、撤销证据归零的关系。 */
        private Duration voidGrace = Duration.ofMinutes(15);

        public Duration getVoidGrace() { return voidGrace; }
        public void setVoidGrace(Duration v) { voidGrace = v; }
    }

    public static class Query {
        private int statementTimeoutMs = 5000;
        private int maxPageSize = 200;
        private int maxSubgraphDepth = 3;
        private int maxSubgraphNodes = 500;
        private int maxPaths = 5;
        private int maxPathDepth = 4;

        public int getStatementTimeoutMs() { return statementTimeoutMs; }
        public void setStatementTimeoutMs(int v) { statementTimeoutMs = v; }
        public int getMaxPageSize() { return maxPageSize; }
        public void setMaxPageSize(int v) { maxPageSize = v; }
        public int getMaxSubgraphDepth() { return maxSubgraphDepth; }
        public void setMaxSubgraphDepth(int v) { maxSubgraphDepth = v; }
        public int getMaxSubgraphNodes() { return maxSubgraphNodes; }
        public void setMaxSubgraphNodes(int v) { maxSubgraphNodes = v; }
        public int getMaxPaths() { return maxPaths; }
        public void setMaxPaths(int v) { maxPaths = v; }
        public int getMaxPathDepth() { return maxPathDepth; }
        public void setMaxPathDepth(int v) { maxPathDepth = v; }
    }

    public List<String> getClassificationLevels() { return classificationLevels; }
    public void setClassificationLevels(List<String> v) { classificationLevels = v; }
    public String getBizUri() { return bizUri; }
    public void setBizUri(String v) { bizUri = v; }
    public boolean isKafkaEnabled() { return kafkaEnabled; }
    public void setKafkaEnabled(boolean v) { kafkaEnabled = v; }
    public Blob getBlob() { return blob; }
    public Upload getUpload() { return upload; }
    public Track getTrack() { return track; }
    public Query getQuery() { return query; }
    public Assessment getAssessment() { return assessment; }
    public Ext getExt() { return ext; }
    public Search getSearch() { return search; }
    public GraphIndex getGraph() { return graph; }
    public Projection getProjection() { return projection; }
    public Embedding getEmbedding() { return embedding; }
    public Kb getKb() { return kb; }
}
