package com.basira.ntf.config;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "ntf")
public class NtfProperties {

    private List<String> topics = new ArrayList<>();
    private String bizUri;
    private Duration grantDefaultTtl = Duration.ofDays(90);
    private String bus = "redis";
    /** 是否启动 Kafka 消费（测试中关闭，直接调用事件入口）。 */
    private boolean kafkaEnabled = true;
    private final Ws ws = new Ws();
    private final Watermark watermark = new Watermark();
    private final Maintenance maintenance = new Maintenance();

    public static class Ws {
        private int maxConnectionsPerAccount = 5;
        private Duration expiryWarning = Duration.ofMinutes(2);

        public int getMaxConnectionsPerAccount() { return maxConnectionsPerAccount; }
        public void setMaxConnectionsPerAccount(int v) { this.maxConnectionsPerAccount = v; }
        public Duration getExpiryWarning() { return expiryWarning; }
        public void setExpiryWarning(Duration v) { this.expiryWarning = v; }
    }

    public static class Watermark {
        private String fontFile;

        public String getFontFile() { return fontFile; }
        public void setFontFile(String fontFile) { this.fontFile = fontFile; }
    }

    public static class Maintenance {
        private Duration messageRetention = Duration.ofDays(180);

        public Duration getMessageRetention() { return messageRetention; }
        public void setMessageRetention(Duration v) { this.messageRetention = v; }
    }

    public List<String> getTopics() { return topics; }
    public void setTopics(List<String> topics) { this.topics = topics; }
    public String getBizUri() { return bizUri; }
    public void setBizUri(String bizUri) { this.bizUri = bizUri; }
    public Duration getGrantDefaultTtl() { return grantDefaultTtl; }
    public void setGrantDefaultTtl(Duration v) { this.grantDefaultTtl = v; }
    public String getBus() { return bus; }
    public void setBus(String bus) { this.bus = bus; }
    public boolean isKafkaEnabled() { return kafkaEnabled; }
    public void setKafkaEnabled(boolean kafkaEnabled) { this.kafkaEnabled = kafkaEnabled; }
    public Ws getWs() { return ws; }
    public Watermark getWatermark() { return watermark; }
    public Maintenance getMaintenance() { return maintenance; }
}
