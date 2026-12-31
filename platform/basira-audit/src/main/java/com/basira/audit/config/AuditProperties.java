package com.basira.audit.config;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "audit")
public class AuditProperties {

    private boolean kafkaEnabled = true;
    /** 预建未来几个月的分区。 */
    private int partitionsAhead = 3;
    private final Anchor anchor = new Anchor();
    private final Store store = new Store();
    private final Rules rules = new Rules();
    private final Query query = new Query();
    private final Export export = new Export();
    private final Archive archive = new Archive();
    /** 审计库容量（字节），用于 SEC-AUDIT-STORAGE；0 表示不检查。 */
    private long storageCapacityBytes;

    /** 锚点签名（Ed25519）。私钥、公钥都从密钥管理系统挂载的文件读取（PKCS#8 / X.509，PEM 或 Base64）。 */
    public static class Anchor {
        private String keyId = "audit-1";
        private String privateKeyFile;
        private String publicKeyFile;
        /** 历史公钥（换钥后校验旧锚点用）：key_id → 公钥文件。 */
        private Map<String, String> previousPublicKeyFiles = new LinkedHashMap<>();

        public String getKeyId() { return keyId; }
        public void setKeyId(String v) { keyId = v; }
        public String getPrivateKeyFile() { return privateKeyFile; }
        public void setPrivateKeyFile(String v) { privateKeyFile = v; }
        public String getPublicKeyFile() { return publicKeyFile; }
        public void setPublicKeyFile(String v) { publicKeyFile = v; }
        public Map<String, String> getPreviousPublicKeyFiles() { return previousPublicKeyFiles; }
        public void setPreviousPublicKeyFiles(Map<String, String> v) { previousPublicKeyFiles = v; }
    }

    /** 对象存储：导出桶（7 天生命周期）、锚点桶（对象锁定，合规模式）。endpoint 为空时不上传。 */
    public static class Store {
        private String endpoint;
        private String publicEndpoint;
        private String region = "us-east-1";
        private String accessKey;
        private String secretKey;
        private String exportBucket = "basira-audit-export";
        private String anchorBucket = "basira-audit-anchor";

        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String v) { endpoint = v; }
        public String getPublicEndpoint() { return publicEndpoint; }
        public void setPublicEndpoint(String v) { publicEndpoint = v; }
        public String getRegion() { return region; }
        public void setRegion(String v) { region = v; }
        public String getAccessKey() { return accessKey; }
        public void setAccessKey(String v) { accessKey = v; }
        public String getSecretKey() { return secretKey; }
        public void setSecretKey(String v) { secretKey = v; }
        public String getExportBucket() { return exportBucket; }
        public void setExportBucket(String v) { exportBucket = v; }
        public String getAnchorBucket() { return anchorBucket; }
        public void setAnchorBucket(String v) { anchorBucket = v; }
    }

    /** SEC-OFF-HOURS 的工作时间（待确认，默认工作日 8:00–20:00）和需要检查的操作。 */
    public static class Rules {
        private String zone = "Asia/Shanghai";
        private int workStartHour = 8;
        private int workEndHour = 20;
        private List<String> workDays = List.of("MONDAY", "TUESDAY", "WEDNESDAY", "THURSDAY", "FRIDAY");
        /** 非工作时间需要告警的操作（前缀匹配）。 */
        private List<String> offHoursActions = List.of("iam.role:", "iam.org-role:", "iam.account:",
                "iam.policy:", "iam.mfa:reset", "iam.delegation:approve");

        public String getZone() { return zone; }
        public void setZone(String v) { zone = v; }
        public int getWorkStartHour() { return workStartHour; }
        public void setWorkStartHour(int v) { workStartHour = v; }
        public int getWorkEndHour() { return workEndHour; }
        public void setWorkEndHour(int v) { workEndHour = v; }
        public List<String> getWorkDays() { return workDays; }
        public void setWorkDays(List<String> v) { workDays = v; }
        public List<String> getOffHoursActions() { return offHoursActions; }
        public void setOffHoursActions(List<String> v) { offHoursActions = v; }
    }

    public static class Query {
        private int maxDays = 31;
        private int maxPage = 200;
        private int timeoutMs = 10_000;
        private int maxVerifyDays = 31;

        public int getMaxDays() { return maxDays; }
        public void setMaxDays(int v) { maxDays = v; }
        public int getMaxPage() { return maxPage; }
        public void setMaxPage(int v) { maxPage = v; }
        public int getTimeoutMs() { return timeoutMs; }
        public void setTimeoutMs(int v) { timeoutMs = v; }
        public int getMaxVerifyDays() { return maxVerifyDays; }
        public void setMaxVerifyDays(int v) { maxVerifyDays = v; }
    }

    /** 归档（第 7 章）：在线保留月数（至少 12）、归档保留年数（对象锁定期）、归档桶（须开启对象锁定）。 */
    public static class Archive {
        private boolean enabled = true;
        private int onlineMonths = 12;
        private int retainYears = 3;
        private String bucket = "basira-audit-archive";
        /** 存储不支持对象锁定时（仅限验证环境）关闭，归档文件照常写入。 */
        private boolean objectLock = true;
        private Duration restoreTtl = Duration.ofDays(7);

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { enabled = v; }
        public int getOnlineMonths() { return onlineMonths; }
        public void setOnlineMonths(int v) { onlineMonths = v; }
        public int getRetainYears() { return retainYears; }
        public void setRetainYears(int v) { retainYears = v; }
        public String getBucket() { return bucket; }
        public void setBucket(String v) { bucket = v; }
        public boolean isObjectLock() { return objectLock; }
        public void setObjectLock(boolean v) { objectLock = v; }
        public Duration getRestoreTtl() { return restoreTtl; }
        public void setRestoreTtl(Duration v) { restoreTtl = v; }
    }

    public static class Export {
        private long maxRows = 1_000_000;
        private Duration retention = Duration.ofDays(7);
        private Duration downloadTtl = Duration.ofMinutes(5);
        private String workDir = System.getProperty("java.io.tmpdir");
        private boolean runnerEnabled = true;

        public long getMaxRows() { return maxRows; }
        public void setMaxRows(long v) { maxRows = v; }
        public Duration getRetention() { return retention; }
        public void setRetention(Duration v) { retention = v; }
        public Duration getDownloadTtl() { return downloadTtl; }
        public void setDownloadTtl(Duration v) { downloadTtl = v; }
        public String getWorkDir() { return workDir; }
        public void setWorkDir(String v) { workDir = v; }
        public boolean isRunnerEnabled() { return runnerEnabled; }
        public void setRunnerEnabled(boolean v) { runnerEnabled = v; }
    }

    public Archive getArchive() { return archive; }

    private final Signature signature = new Signature();

    public Signature getSignature() { return signature; }

    /** 审计事件的发送方签名核对（评审 Z18）。 */
    public static class Signature {
        /** off / warn / enforce */
        private String mode = "warn";
        /** 各服务签名密钥所在目录（文件名为服务名）。 */
        private String keysDir;

        public String getMode() { return mode; }
        public void setMode(String v) { mode = v; }
        public String getKeysDir() { return keysDir; }
        public void setKeysDir(String v) { keysDir = v; }
    }
    public boolean isKafkaEnabled() { return kafkaEnabled; }
    public void setKafkaEnabled(boolean v) { kafkaEnabled = v; }
    public int getPartitionsAhead() { return partitionsAhead; }
    public void setPartitionsAhead(int v) { partitionsAhead = v; }
    public Anchor getAnchor() { return anchor; }
    public Store getStore() { return store; }
    public Rules getRules() { return rules; }
    public Query getQuery() { return query; }
    public Export getExport() { return export; }
    public long getStorageCapacityBytes() { return storageCapacityBytes; }
    public void setStorageCapacityBytes(long v) { storageCapacityBytes = v; }
}
