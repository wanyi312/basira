package com.basira.source.collect;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * 信源健康状态（《信源服务详细设计》4.1、4.2）。优先级：停用 → 离线 → 错误率高 → 数据延迟 → 正常。
 */
public final class HealthEvaluator {

    private HealthEvaluator() {
    }

    /** 默认的数据新鲜度阈值：航迹 2 分钟，新闻、社交媒体 2 小时；其他类型不检查。信源配置 {@code freshness_seconds} 可覆盖。 */
    public static Duration freshness(SourceRecord s) {
        if (s.config().has("freshness_seconds")) {
            int v = s.config().path("freshness_seconds").asInt(0);
            return v > 0 ? Duration.ofSeconds(v) : null;
        }
        return switch (s.type()) {
            case "adsb", "ais" -> Duration.ofMinutes(2);
            case "news", "osint" -> Duration.ofHours(2);
            default -> null;
        };
    }

    public static String evaluate(SourceRecord s, int consecutiveFailures, List<String> recentOutcomes, Instant lastItemAt,
                                  Instant now, int offlineAfter, double degradedRate) {
        if (!s.enabled()) {
            return "MAINTENANCE";
        }
        if (consecutiveFailures >= offlineAfter) {
            return "OFFLINE";
        }
        if (recentOutcomes.isEmpty()) {
            return "UNKNOWN";
        }
        long failed = recentOutcomes.stream().filter(o -> o.equals("FAILED")).count();
        if (recentOutcomes.size() >= 5 && (double) failed / recentOutcomes.size() > degradedRate) {
            return "DEGRADED";
        }
        if (consecutiveFailures > 0) {
            // 偶发一次失败不改变状态；连续失败到阈值才离线
            return switch (s.status()) {
                case "ONLINE", "DELAYED", "DEGRADED" -> s.status();
                default -> "UNKNOWN";
            };
        }
        Duration fresh = freshness(s);
        if (fresh != null && lastItemAt != null && Duration.between(lastItemAt, now).compareTo(fresh) > 0) {
            return "DELAYED";
        }
        return "ONLINE";
    }
}
