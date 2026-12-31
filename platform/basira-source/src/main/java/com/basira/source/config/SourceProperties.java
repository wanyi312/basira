package com.basira.source.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "source")
public class SourceProperties {

    /** 数据/知识服务地址。 */
    private String dataUri;
    /** 租约存放处：redis（多实例）或 memory（单实例、测试）。 */
    private String lease = "redis";
    /** 航迹批次发往：kafka 或 memory（测试）。 */
    private String trackSink = "kafka";
    /** 密级档，从低到高。最高一档的素材不会发往外部模型（模型引擎服务）。 */
    private List<String> classificationLevels = new ArrayList<>(List.of("UNCLASSIFIED", "INTERNAL", "CONFIDENTIAL", "SECRET"));
    private Duration fingerprintRetention = Duration.ofDays(30);
    private Duration runRetention = Duration.ofDays(30);
    private final Collector collector = new Collector();
    private final Egress egress = new Egress();
    private final Upload upload = new Upload();
    private final Search search = new Search();
    private final Situation situation = new Situation();

    public static class Collector {
        /** 是否在本实例运行采集（source-collector 部署单元为 true，source-api 为 false）。 */
        private boolean enabled = true;
        /** 实例标识，默认取主机名。 */
        private String workerId;
        private Duration tick = Duration.ofSeconds(1);
        private Duration leaseTtl = Duration.ofSeconds(30);
        private Duration leaseRenew = Duration.ofSeconds(10);
        /** 连续失败多少次进入 OFFLINE。 */
        private int offlineAfterFailures = 3;
        /** 最近多少次采集计算错误率，以及进入 DEGRADED 的错误率。 */
        private int errorWindow = 20;
        private double degradedErrorRate = 0.3;
        private Duration maxBackoff = Duration.ofMinutes(10);
        /** 流式信源超过这么久没有收到消息时断开重连（信源配置 stale_seconds 可以覆盖）。 */
        private Duration streamStaleAfter = Duration.ofMinutes(5);
        private int threads = 8;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { enabled = v; }
        public String getWorkerId() { return workerId; }
        public void setWorkerId(String v) { workerId = v; }
        public Duration getTick() { return tick; }
        public void setTick(Duration v) { tick = v; }
        public Duration getLeaseTtl() { return leaseTtl; }
        public void setLeaseTtl(Duration v) { leaseTtl = v; }
        public Duration getLeaseRenew() { return leaseRenew; }
        public void setLeaseRenew(Duration v) { leaseRenew = v; }
        public int getOfflineAfterFailures() { return offlineAfterFailures; }
        public void setOfflineAfterFailures(int v) { offlineAfterFailures = v; }
        public int getErrorWindow() { return errorWindow; }
        public void setErrorWindow(int v) { errorWindow = v; }
        public double getDegradedErrorRate() { return degradedErrorRate; }
        public void setDegradedErrorRate(double v) { degradedErrorRate = v; }
        public Duration getMaxBackoff() { return maxBackoff; }
        public Duration getStreamStaleAfter() { return streamStaleAfter; }
        public void setStreamStaleAfter(Duration v) { streamStaleAfter = v; }
        public void setMaxBackoff(Duration v) { maxBackoff = v; }
        public int getThreads() { return threads; }
        public void setThreads(int v) { threads = v; }
    }

    public static class Egress {
        /** 出口代理，如 squid.basira-egress:3128；为空时直连（仅开发环境）。 */
        private String proxy;
        /** 凭据目录（Kubernetes Secret 挂载），文件名为凭据引用。 */
        private String credentialsDir = "/var/run/secrets/basira/sources";
        private Duration connectTimeout = Duration.ofSeconds(10);
        private Duration requestTimeout = Duration.ofSeconds(30);
        private int maxResponseBytes = 20 * 1024 * 1024;

        public String getProxy() { return proxy; }
        public void setProxy(String v) { proxy = v; }
        public String getCredentialsDir() { return credentialsDir; }
        public void setCredentialsDir(String v) { credentialsDir = v; }
        public Duration getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(Duration v) { connectTimeout = v; }
        public Duration getRequestTimeout() { return requestTimeout; }
        public void setRequestTimeout(Duration v) { requestTimeout = v; }
        public int getMaxResponseBytes() { return maxResponseBytes; }
        public void setMaxResponseBytes(int v) { maxResponseBytes = v; }
    }

    public static class Upload {
        /** 与模型引擎一次能处理的音频上限一致（200 MB），超过的在上传时就拒绝，而不是处理时失败（第 2 批实测第 21 项）。 */
        private long maxAudioBytes = 200L * 1024 * 1024;
        private long maxOtherBytes = 200L * 1024 * 1024;
        private Duration maxAudioDuration = Duration.ofHours(6);
        private Duration urlTtl = Duration.ofMinutes(15);
        /** 没有配置组织策略时的默认值。 */
        private long defaultDailyBytes = 20L * 1024 * 1024 * 1024;
        private String defaultMaxClassification = "INTERNAL";
        /** 校验中断（实例重启、病毒扫描不可用）多久后重新校验。 */
        private Duration revalidateAfter = Duration.ofMinutes(10);
        private int maxAttempts = 6;
        private String ffprobe = "ffprobe";
        private String clamdHost;
        private int clamdPort = 3310;

        public long getMaxAudioBytes() { return maxAudioBytes; }
        public void setMaxAudioBytes(long v) { maxAudioBytes = v; }
        public long getMaxOtherBytes() { return maxOtherBytes; }
        public void setMaxOtherBytes(long v) { maxOtherBytes = v; }
        public Duration getMaxAudioDuration() { return maxAudioDuration; }
        public void setMaxAudioDuration(Duration v) { maxAudioDuration = v; }
        public Duration getUrlTtl() { return urlTtl; }
        public void setUrlTtl(Duration v) { urlTtl = v; }
        public long getDefaultDailyBytes() { return defaultDailyBytes; }
        public void setDefaultDailyBytes(long v) { defaultDailyBytes = v; }
        public String getDefaultMaxClassification() { return defaultMaxClassification; }
        public void setDefaultMaxClassification(String v) { defaultMaxClassification = v; }
        public Duration getRevalidateAfter() { return revalidateAfter; }
        public void setRevalidateAfter(Duration v) { revalidateAfter = v; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int v) { maxAttempts = v; }
        public String getFfprobe() { return ffprobe; }
        public void setFfprobe(String v) { ffprobe = v; }
        public String getClamdHost() { return clamdHost; }
        public void setClamdHost(String v) { clamdHost = v; }
        public int getClamdPort() { return clamdPort; }
        public void setClamdPort(int v) { clamdPort = v; }
    }

    public String getDataUri() { return dataUri; }
    public void setDataUri(String v) { dataUri = v; }
    public String getLease() { return lease; }
    public void setLease(String v) { lease = v; }
    public String getTrackSink() { return trackSink; }
    public void setTrackSink(String v) { trackSink = v; }
    public List<String> getClassificationLevels() { return classificationLevels; }
    public void setClassificationLevels(List<String> v) { classificationLevels = v; }
    public Duration getFingerprintRetention() { return fingerprintRetention; }
    public void setFingerprintRetention(Duration v) { fingerprintRetention = v; }
    public Duration getRunRetention() { return runRetention; }
    public void setRunRetention(Duration v) { runRetention = v; }
    public Collector getCollector() { return collector; }
    public Egress getEgress() { return egress; }
    public Upload getUpload() { return upload; }
    public Search getSearch() { return search; }
    public Situation getSituation() { return situation; }

    /**
     * 态势总览的地图（《信源服务详细设计》第 13 章）：底图瓦片、字体和公开态势图层都经本服务取，浏览器不直接访问外部网站。
     */
    public static class Situation {
        /** 公开态势图层聚合服务（Shadowbroker 后端）地址，空表示不提供态势图层。 */
        private String feedUrl = "";
        /** 聚合服务的管理密钥，用于设定开启哪些图层。 */
        private String feedAdminKey = "";
        /** 在聚合服务上开启（true）或关闭（false）的图层；未列出的保持聚合服务的默认值。 */
        private java.util.Map<String, Boolean> feedLayers = new java.util.LinkedHashMap<>();
        /** 多久重新设定一次图层（聚合服务重启后图层设置会丢失）。 */
        private Duration feedSyncInterval = Duration.ofMinutes(5);
        /** 态势数据在本服务缓存多久：所有用户共用一份，避免聚合服务按来源地址限速。 */
        private Duration liveCacheTtl = Duration.ofSeconds(10);
        private Duration feedTimeout = Duration.ofSeconds(25);
        /** 栅格底图瓦片地址模板（{z}/{x}/{y}），空表示不提供底图。 */
        private String tileUrl = "";
        /** 底图服务的访问密钥，替换地址模板中的 {key}（例如 CARTO）；取自密钥，不写日志。 */
        private String tileKey = "";
        /** 地图字体地址模板（{fontstack}/{range}）。 */
        private String glyphUrl = "";
        private int tileMaxZoom = 17;
        /** 瓦片、字体缓存的总字节数上限。 */
        private long tileCacheBytes = 256L * 1024 * 1024;
        private Duration tileTimeout = Duration.ofSeconds(15);
        /** 底图版权说明，显示在地图右下角。 */
        private String attribution = "";

        public String getFeedUrl() { return feedUrl; }
        public void setFeedUrl(String v) { feedUrl = v == null ? "" : v.replaceAll("/+$", ""); }
        public String getFeedAdminKey() { return feedAdminKey; }
        public void setFeedAdminKey(String v) { feedAdminKey = v == null ? "" : v; }
        public java.util.Map<String, Boolean> getFeedLayers() { return feedLayers; }
        public void setFeedLayers(java.util.Map<String, Boolean> v) { feedLayers = v; }
        public Duration getFeedSyncInterval() { return feedSyncInterval; }
        public void setFeedSyncInterval(Duration v) { feedSyncInterval = v; }
        public Duration getLiveCacheTtl() { return liveCacheTtl; }
        public void setLiveCacheTtl(Duration v) { liveCacheTtl = v; }
        public Duration getFeedTimeout() { return feedTimeout; }
        public void setFeedTimeout(Duration v) { feedTimeout = v; }
        public String getTileUrl() { return tileUrl; }
        public void setTileUrl(String v) { tileUrl = v == null ? "" : v; }
        public String getTileKey() { return tileKey; }
        public void setTileKey(String v) { tileKey = v == null ? "" : v.trim(); }
        public String getGlyphUrl() { return glyphUrl; }
        public void setGlyphUrl(String v) { glyphUrl = v == null ? "" : v; }
        public int getTileMaxZoom() { return tileMaxZoom; }
        public void setTileMaxZoom(int v) { tileMaxZoom = v; }
        public long getTileCacheBytes() { return tileCacheBytes; }
        public void setTileCacheBytes(long v) { tileCacheBytes = v; }
        public Duration getTileTimeout() { return tileTimeout; }
        public void setTileTimeout(Duration v) { tileTimeout = v; }
        public String getAttribution() { return attribution; }
        public void setAttribution(String v) { attribution = v == null ? "" : v; }
    }

    /** 按需搜索的配额。 */
    public static class Search {
        private int dailyPerOrg = 500;
        private int hourlyPerUser = 60;
        private int maxResults = 20;

        public int getDailyPerOrg() { return dailyPerOrg; }
        public void setDailyPerOrg(int v) { dailyPerOrg = v; }
        public int getHourlyPerUser() { return hourlyPerUser; }
        public void setHourlyPerUser(int v) { hourlyPerUser = v; }
        public int getMaxResults() { return maxResults; }
        public void setMaxResults(int v) { maxResults = v; }
    }
}
