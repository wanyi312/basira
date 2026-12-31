package com.basira.model.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "model")
public class ModelProperties {

    /** 密级档，从低到高；最后一档在任何情况下都不发往外部提供方（4.2）。 */
    private List<String> classificationLevels = new ArrayList<>(List.of("UNCLASSIFIED", "INTERNAL", "CONFIDENTIAL", "SECRET"));
    /**
     * 外部提供方能处理的最高密级（部署配置，不能在管理台修改）。默认 INTERNAL：“秘密”及以上一律不发往外部，
     * 外部提供方的 max_classification 也不能配得更高（评审 Z02）。
     */
    private String externalCeiling = "INTERNAL";
    /** 翻译目标语种（平台配置项）；与原文同语种的不翻译。 */
    private String translateTarget = "zh";
    /** 处理流水线的翻译目标语言（与原文相同的跳过）；第一个可用的作为主译文（translation 字段）。 */
    private List<String> translateTargets = new ArrayList<>(List.of("zh", "en", "ar"));
    private String dataUri = "http://basira-data:8087";
    private String bizUri = "http://basira-biz:8082";
    private boolean kafkaEnabled = true;
    /** 模型提供方凭据（API Key）挂载目录，每个文件一个凭据，文件名即 credential_ref。 */
    private String credentialsDir = "/var/run/secrets/basira/models";
    /** 外部提供方经出口代理访问（host:port）；为空表示直连（仅开发环境）。 */
    private String egressProxy;
    /** 识别为内容审核拒绝的错误编码（16.9）；为空时用内置默认值。 */
    private List<String> contentRejectionCodes = new ArrayList<>();
    private final Scheduler scheduler = new Scheduler();
    private final Worker worker = new Worker();
    private final Quota quota = new Quota();
    private final Breaker breaker = new Breaker();
    private final Voiceprint voiceprint = new Voiceprint();
    private final Capacity capacity = new Capacity();
    private final Credential credential = new Credential();

    /** 管理台录入的凭据（4.5）。 */
    public static class Credential {
        /** AES-256 密钥（Base64，32 字节），来自 MODEL_CREDENTIAL_KEY；为空时不能在管理台录入凭据，只能用挂载的凭据文件。 */
        private String key;
        /** 解密后的凭据在每个实例内缓存的时间（换 Key 后最迟这么久生效）。 */
        private Duration cache = Duration.ofSeconds(30);

        public String getKey() { return key; }
        public void setKey(String v) { key = v; }
        public Duration getCache() { return cache; }
        public void setCache(Duration v) { cache = v; }
    }

    /** 容量控制（4.5）。 */
    public static class Capacity {
        /** 每个提供方为页面调用预留的并发比例；批量处理最多用到“并发上限 − 预留”。并发上限为 1 时不预留。 */
        private int interactiveReservePercent = 20;
        /** 页面调用在所有模型都满时最多等待多久。 */
        private Duration interactiveWait = Duration.ofSeconds(3);
        /** 批量处理遇到每分钟请求数、令牌数上限时最多等待多久（超过则步骤稍后重试）。 */
        private Duration pacingWait = Duration.ofSeconds(65);
        /** 所有模型都满时步骤多久后再试。 */
        private Duration busyRetry = Duration.ofSeconds(5);
        /** 可选步骤（如摘要）因模型繁忙等待超过此时长时跳过，并标记为“因繁忙跳过”，空闲时可重新处理补上。 */
        private Duration optionalBusySkip = Duration.ofMinutes(10);
        /** 云服务没有给出 Retry-After 时的冷却时长，以及冷却时长的上限。 */
        private Duration defaultRetryAfter = Duration.ofSeconds(5);
        private Duration maxCooldown = Duration.ofSeconds(60);
        /** 被限流后临时下调的并发每隔多久加 1，直到恢复配置值（期间没有再被限流）。 */
        private Duration raiseInterval = Duration.ofSeconds(10);
        /** 积压提醒：某能力因繁忙等待的步骤数超过此值，或最早的已等待超过此时长时，提醒系统管理员（每小时一次）。 */
        private int backlogAlertSteps = 500;
        private Duration backlogAlertAge = Duration.ofMinutes(30);

        public int getInteractiveReservePercent() { return interactiveReservePercent; }
        public void setInteractiveReservePercent(int v) { interactiveReservePercent = v; }
        public Duration getInteractiveWait() { return interactiveWait; }
        public void setInteractiveWait(Duration v) { interactiveWait = v; }
        public Duration getPacingWait() { return pacingWait; }
        public void setPacingWait(Duration v) { pacingWait = v; }
        public Duration getBusyRetry() { return busyRetry; }
        public void setBusyRetry(Duration v) { busyRetry = v; }
        public Duration getOptionalBusySkip() { return optionalBusySkip; }
        public void setOptionalBusySkip(Duration v) { optionalBusySkip = v; }
        public Duration getDefaultRetryAfter() { return defaultRetryAfter; }
        public void setDefaultRetryAfter(Duration v) { defaultRetryAfter = v; }
        public Duration getMaxCooldown() { return maxCooldown; }
        public void setMaxCooldown(Duration v) { maxCooldown = v; }
        public Duration getRaiseInterval() { return raiseInterval; }
        public void setRaiseInterval(Duration v) { raiseInterval = v; }
        public int getBacklogAlertSteps() { return backlogAlertSteps; }
        public void setBacklogAlertSteps(int v) { backlogAlertSteps = v; }
        public Duration getBacklogAlertAge() { return backlogAlertAge; }
        public void setBacklogAlertAge(Duration v) { backlogAlertAge = v; }
    }

    public Capacity getCapacity() { return capacity; }
    public Credential getCredential() { return credential; }

    /** 声纹库（第 6 章）。 */
    public static class Voiceprint {
        /** AES-256 密钥（Base64，32 字节），来自 MODEL_VOICEPRINT_KEY；为空时不能登记，流水线只提取不比对。 */
        private String key;
        private double threshold = 0.7;
        private int topK = 5;
        private long minEnrollMs = 5000;
        private long minSearchMs = 3000;

        public String getKey() { return key; }
        public void setKey(String v) { key = v; }
        public double getThreshold() { return threshold; }
        public void setThreshold(double v) { threshold = v; }
        public int getTopK() { return topK; }
        public void setTopK(int v) { topK = v; }
        public long getMinEnrollMs() { return minEnrollMs; }
        public void setMinEnrollMs(long v) { minEnrollMs = v; }
        public long getMinSearchMs() { return minSearchMs; }
        public void setMinSearchMs(long v) { minSearchMs = v; }
    }

    public Voiceprint getVoiceprint() { return voiceprint; }

    public static class Worker {
        /** 工作节点发送心跳的间隔（随投递消息告知）。 */
        private Duration heartbeatInterval = Duration.ofSeconds(20);
        /** 每次心跳把租约延长到“现在 + 此时长”。 */
        private Duration heartbeatLease = Duration.ofSeconds(90);

        public Duration getHeartbeatInterval() { return heartbeatInterval; }
        public void setHeartbeatInterval(Duration v) { heartbeatInterval = v; }
        public Duration getHeartbeatLease() { return heartbeatLease; }
        public void setHeartbeatLease(Duration v) { heartbeatLease = v; }
    }

    public static class Scheduler {
        /** 关闭时不执行作业（测试中手动驱动）。 */
        private boolean enabled = true;
        private long tickMs = 1000;
        private int batch = 32;
        private int threads = 16;
        private int maxAttempts = 3;
        private Duration retryBase = Duration.ofSeconds(10);
        /** 没有可用提供方、或配额暂时用满时多久后再试。 */
        private Duration waitRetry = Duration.ofSeconds(60);
        /** 排队等待上限，计入超时（3.4）。 */
        private Duration queueAllowance = Duration.ofSeconds(30);
        /** 本实例执行的步骤多久续租一次（毫秒）。 */
        private long leaseRenewIntervalMs = 30_000;
        /** 每次续租把租约延长到“现在 + 此时长”，应明显大于续租间隔。 */
        private Duration leaseRenew = Duration.ofSeconds(90);
        /** 一个步骤最多执行多久：超过后不再续租，租约到期后重新排队。 */
        private Duration maxRun = Duration.ofMinutes(30);

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { enabled = v; }
        public long getTickMs() { return tickMs; }
        public void setTickMs(long v) { tickMs = v; }
        public int getBatch() { return batch; }
        public void setBatch(int v) { batch = v; }
        public int getThreads() { return threads; }
        public void setThreads(int v) { threads = v; }
        public int getMaxAttempts() { return maxAttempts; }
        public void setMaxAttempts(int v) { maxAttempts = v; }
        public Duration getRetryBase() { return retryBase; }
        public void setRetryBase(Duration v) { retryBase = v; }
        public Duration getWaitRetry() { return waitRetry; }
        public void setWaitRetry(Duration v) { waitRetry = v; }
        public Duration getQueueAllowance() { return queueAllowance; }
        public void setQueueAllowance(Duration v) { queueAllowance = v; }
        public long getLeaseRenewIntervalMs() { return leaseRenewIntervalMs; }
        public void setLeaseRenewIntervalMs(long v) { leaseRenewIntervalMs = v; }
        public Duration getLeaseRenew() { return leaseRenew; }
        public void setLeaseRenew(Duration v) { leaseRenew = v; }
        public Duration getMaxRun() { return maxRun; }
        public void setMaxRun(Duration v) { maxRun = v; }
    }

    public static class Quota {
        /** 没有单独配置时的默认值。 */
        private int defaultConcurrency = 8;
        private long defaultDailyLimit = 10_000_000;

        public int getDefaultConcurrency() { return defaultConcurrency; }
        public void setDefaultConcurrency(int v) { defaultConcurrency = v; }
        public long getDefaultDailyLimit() { return defaultDailyLimit; }
        public void setDefaultDailyLimit(long v) { defaultDailyLimit = v; }
    }

    public static class Breaker {
        private int window = 20;
        private double failureRate = 0.5;
        private int consecutiveFailures = 5;
        private Duration openFor = Duration.ofSeconds(30);

        public int getWindow() { return window; }
        public void setWindow(int v) { window = v; }
        public double getFailureRate() { return failureRate; }
        public void setFailureRate(double v) { failureRate = v; }
        public int getConsecutiveFailures() { return consecutiveFailures; }
        public void setConsecutiveFailures(int v) { consecutiveFailures = v; }
        public Duration getOpenFor() { return openFor; }
        public void setOpenFor(Duration v) { openFor = v; }
    }

    public List<String> getClassificationLevels() { return classificationLevels; }
    public void setClassificationLevels(List<String> v) { classificationLevels = v; }
    public String getTranslateTarget() { return translateTarget; }
    public void setTranslateTarget(String v) { translateTarget = v; }
    public List<String> getTranslateTargets() { return translateTargets; }
    public void setTranslateTargets(List<String> v) { translateTargets = v; }
    public String getDataUri() { return dataUri; }
    public void setDataUri(String v) { dataUri = v; }
    public String getBizUri() { return bizUri; }
    public void setBizUri(String v) { bizUri = v; }
    public boolean isKafkaEnabled() { return kafkaEnabled; }
    public void setKafkaEnabled(boolean v) { kafkaEnabled = v; }
    public String getCredentialsDir() { return credentialsDir; }
    public void setCredentialsDir(String v) { credentialsDir = v; }
    public String getEgressProxy() { return egressProxy; }
    public void setEgressProxy(String v) { egressProxy = v; }
    public List<String> getContentRejectionCodes() { return contentRejectionCodes; }
    public void setContentRejectionCodes(List<String> v) { contentRejectionCodes = v; }
    public Scheduler getScheduler() { return scheduler; }
    public Worker getWorker() { return worker; }
    public Quota getQuota() { return quota; }
    public Breaker getBreaker() { return breaker; }

    /** 密级的序号；未知的密级按最高处理（宁严勿宽）。 */
    public int rank(String level) {
        int i = classificationLevels.indexOf(level);
        return i < 0 ? classificationLevels.size() - 1 : i;
    }

    public String getExternalCeiling() { return externalCeiling; }
    public void setExternalCeiling(String v) { externalCeiling = v; }

    /** 该密级的数据能否交给外部提供方（不高于 externalCeiling，且不是最高档）。未知密级按最高处理。 */
    public boolean externalPermits(String level) {
        return !isHighest(level) && rank(level) <= rank(externalCeiling);
    }

    public boolean isHighest(String level) {
        return rank(level) >= classificationLevels.size() - 1;
    }
}
