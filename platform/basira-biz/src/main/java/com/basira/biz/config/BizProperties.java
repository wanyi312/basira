package com.basira.biz.config;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "biz")
public class BizProperties {

    private String dataUri = "http://basira-data:8087";
    private String ntfUri = "http://basira-ntf:8083";
    /** 规则试运行：航迹事实每条航迹每隔多少分钟记录一个样本。 */
    private long dryRunTrackSampleMinutes = 10;
    /** 只供规则判断、不保存的航迹点（态势全球航迹，约 1 万条航迹）的试运行抽样间隔。 */
    private long dryRunUnarchivedSampleMinutes = 30;
    /** 模型引擎服务（问答、报告起草）。 */
    private String modelUri = "http://basira-model:8085";
    /** 部署单元（12 章）：worker 消费素材事件做融合；worker-track 消费航迹批次；scheduler 执行定时任务。同一个代码包按需开启。 */
    private boolean worker = true;
    private boolean workerTrack = true;
    private boolean scheduler = true;
    private boolean kafkaEnabled = true;
    /** 素材类型 → 信源族（3.2）。未列出的类型按 osint 处理。 */
    private Map<String, String> sourceFamilies = new LinkedHashMap<>(Map.of(
            "audio", "sigint", "intercept", "sigint", "adsb", "air_picture", "ais", "air_picture"));
    /** 告警时限默认值（分钟，待确认第 14 章），规则未指定 sla_minutes 时使用。 */
    private Map<String, Integer> slaMinutes = new LinkedHashMap<>(Map.of("critical", 15, "high", 30, "medium", 240, "low", 1440));
    /** 报告 PDF 使用的字体文件（TrueType 轮廓），逗号分隔，按顺序回退，如 Noto Sans SC、Noto Naskh Arabic；未配置时只能显示 ASCII 字符。 */
    private String pdfFontFiles;
    /** 报告文件（PDF、Word）中时间的显示时区；文件会被转给不同时区的人，所以同时写出 UTC 偏移。 */
    private String reportZone = "Asia/Shanghai";
    /** 旧配置项（单个字体文件），与 pdfFontFiles 合并。 */
    private String pdfFontFile;
    private Duration aggregateTimeout = Duration.ofSeconds(2);
    /** 态势总览告警流的条数上限。 */
    private int overviewFeedLimit = 200;
    private Duration watchRefresh = Duration.ofSeconds(30);
    private int regexTimeoutMs = 100;
    /** 航迹异常告警保留的航迹段：命中点之前多长时间（待确认问题第 16、39 项：被引用的航迹段在原始点删除后保留）。 */
    private Duration trackSegmentBefore = Duration.ofMinutes(30);
    /** 研判结论默认有效期（待确认第 14 章）。 */
    private Duration assessmentValidity = Duration.ofDays(90);

    public String getDataUri() { return dataUri; }
    public void setDataUri(String v) { dataUri = v; }
    public String getNtfUri() { return ntfUri; }
    public String getModelUri() { return modelUri; }
    public long getDryRunTrackSampleMinutes() { return dryRunTrackSampleMinutes; }
    public void setDryRunTrackSampleMinutes(long v) { dryRunTrackSampleMinutes = v; }
    public long getDryRunUnarchivedSampleMinutes() { return dryRunUnarchivedSampleMinutes; }
    public void setDryRunUnarchivedSampleMinutes(long v) { dryRunUnarchivedSampleMinutes = v; }
    public void setModelUri(String v) { modelUri = v; }
    public void setNtfUri(String v) { ntfUri = v; }
    public boolean isWorker() { return worker; }
    public void setWorker(boolean v) { worker = v; }
    public boolean isWorkerTrack() { return workerTrack; }
    public void setWorkerTrack(boolean v) { workerTrack = v; }
    public boolean isScheduler() { return scheduler; }
    public void setScheduler(boolean v) { scheduler = v; }
    public boolean isKafkaEnabled() { return kafkaEnabled; }
    public void setKafkaEnabled(boolean v) { kafkaEnabled = v; }
    public Map<String, String> getSourceFamilies() { return sourceFamilies; }
    public void setSourceFamilies(Map<String, String> v) { sourceFamilies = v; }
    public Map<String, Integer> getSlaMinutes() { return slaMinutes; }

    /**
     * 认领后的处置时限（分钟，按严重度；评审 Z52 系统内部分，决策 8 定下各级时限后按决定调整）。
     * 超时后按 {@link #slaMinutes} 的间隔重复提醒，最多 {@link #slaReminders} 次。
     */
    private Map<String, Integer> handleMinutes = new LinkedHashMap<>(Map.of("critical", 120, "high", 480, "medium", 2880, "low", 10080));
    private int slaReminders = 3;

    public Map<String, Integer> getHandleMinutes() { return handleMinutes; }
    public void setHandleMinutes(Map<String, Integer> v) { handleMinutes = v; }
    public int getSlaReminders() { return slaReminders; }
    public void setSlaReminders(int v) { slaReminders = v; }
    public void setSlaMinutes(Map<String, Integer> v) { slaMinutes = v; }
    public String getPdfFontFile() { return pdfFontFile; }
    public String getPdfFontFiles() { return pdfFontFiles; }
    public String getReportZone() { return reportZone; }
    public void setReportZone(String v) { reportZone = v; }
    public void setPdfFontFiles(String v) { pdfFontFiles = v; }
    /** 配置的全部字体文件（先 pdfFontFiles，再旧的 pdfFontFile）。 */
    public java.util.List<String> pdfFonts() {
        java.util.List<String> l = new java.util.ArrayList<>(com.basira.sdk.doc.PdfText.split(pdfFontFiles));
        l.addAll(com.basira.sdk.doc.PdfText.split(pdfFontFile));
        return l;
    }
    public void setPdfFontFile(String v) { pdfFontFile = v; }
    public int getOverviewFeedLimit() { return overviewFeedLimit; }
    public void setOverviewFeedLimit(int v) { overviewFeedLimit = v; }
    public Duration getAggregateTimeout() { return aggregateTimeout; }
    public void setAggregateTimeout(Duration v) { aggregateTimeout = v; }
    public Duration getWatchRefresh() { return watchRefresh; }
    public Duration getTrackSegmentBefore() { return trackSegmentBefore; }
    public void setTrackSegmentBefore(Duration v) { trackSegmentBefore = v; }
    public void setWatchRefresh(Duration v) { watchRefresh = v; }
    public int getRegexTimeoutMs() { return regexTimeoutMs; }
    public void setRegexTimeoutMs(int v) { regexTimeoutMs = v; }
    public Duration getAssessmentValidity() { return assessmentValidity; }
    public void setAssessmentValidity(Duration v) { assessmentValidity = v; }

    public String sourceFamily(String sourceType) {
        return sourceType == null ? "osint" : sourceFamilies.getOrDefault(sourceType, "osint");
    }
}
