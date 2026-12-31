package com.basira.biz.factcheck;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 事实检测的计分规则（doc/事实检测设计.md 第 2 节）：模型只判断每条声明被哪些对照材料支持或反驳，分数在这里按规则计算。
 * 支持平台数只算其他平台：同一家媒体的其他报道不算独立印证。
 */
public final class FactCheckScore {

    private FactCheckScore() {
    }

    /** 一条声明的判断：对照材料编号。 */
    public record Judged(String claim, List<String> supportedBy, List<String> contradictedBy, String note) {
    }

    /** 计分后的声明。 */
    public record Scored(String claim, String status, int score, int platforms, List<String> supportedBy, List<String> contradictedBy,
                         String note) {
    }

    public record Result(String verdict, int score, List<Scored> claims) {
    }

    /**
     * @param platformOf 对照材料编号 → 平台
     * @param own        被检测文章的平台
     */
    public static Result score(List<Judged> claims, Map<String, String> platformOf, String own) {
        List<Scored> out = new ArrayList<>();
        for (Judged c : claims) {
            Set<String> platforms = new HashSet<>();
            for (String ref : c.supportedBy()) {
                String p = platformOf.get(ref);
                if (p != null && !p.equals(own)) {
                    platforms.add(p);
                }
            }
            int k = platforms.size();
            int against = c.contradictedBy().size();
            String status;
            int s;
            if (against > 0) {
                status = k > 0 ? "disputed" : "contradicted";
                s = k > 0 ? 40 : 10;
            } else if (k >= 2) {
                status = "corroborated";
                s = 100;
            } else if (k == 1) {
                status = "corroborated";
                s = 75;
            } else {
                status = "unverified";
                s = 50;
            }
            out.add(new Scored(c.claim(), status, s, k, c.supportedBy(), c.contradictedBy(), c.note()));
        }
        int total = out.isEmpty() ? 0 : (int) Math.round(out.stream().mapToInt(Scored::score).average().orElse(0));
        return new Result(level(total), total, out);
    }

    public static String level(int score) {
        return score >= 75 ? "high" : score >= 50 ? "medium" : "low";
    }

    /**
     * 选对照材料：先给每个平台取得分最高的一篇（不含被检测文章的平台），再补同平台和其他报道，最多 {@code max} 篇。
     * @param reports same-event 的报道（含 score、source_id、source_type）
     */
    public static List<Map<String, Object>> pick(List<Map<String, Object>> reports, String own, int max) {
        List<Map<String, Object>> sorted = new ArrayList<>(reports);
        sorted.sort((a, b) -> Integer.compare(((Number) b.get("score")).intValue(), ((Number) a.get("score")).intValue()));
        Map<String, Map<String, Object>> best = new LinkedHashMap<>();
        for (Map<String, Object> r : sorted) {
            String p = platform(r);
            if (!p.equals(own)) {
                best.putIfAbsent(p, r);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(best.values());
        for (Map<String, Object> r : sorted) {
            if (out.size() >= max) {
                break;
            }
            if (!out.contains(r)) {
                out.add(r);
            }
        }
        return out.size() > max ? out.subList(0, max) : out;
    }

    /** 平台键：信源 ID；没有时为来源类型（与数据服务的 same-event 一致）。 */
    public static String platform(Map<String, Object> asset) {
        Object s = asset.get("source_id");
        return s instanceof String id && !id.isBlank() ? id : String.valueOf(asset.get("source_type"));
    }
}
