package com.basira.source.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

/** 归一化条目：文本素材或航迹点。 */
public sealed interface Normalized {

    /**
     * 文本类条目（新闻、帖文、搜索结果）。
     *
     * @param raw 原始内容，作为原始层保存
     */
    record TextItem(String externalId, String url, String title, String body, String author, Instant publishedAt,
                    String language, Double lat, Double lng, JsonNode raw) implements Normalized {
    }

    /**
     * 地理栅格格子（批量导入，如 gpsjam 的导航精度降级比例）。同一轮中同一图层、同一天的格子一起写入数据/知识服务，
     * 替换这一天原有的数据。指标只能是数值或空。
     */
    record GeoCell(String layer, String h3, java.time.LocalDate day, java.util.Map<String, Object> metrics) implements Normalized {
    }

    /**
     * 航迹点。单位：高度英尺、速度节、航向度、时间 UTC。
     * {@code category}：细分类别（民航 commercial、私人 private、公务机 business_jet、军机 military、重点跟踪 tracked；
     * 船舶为船型，如 cargo、tanker、military_vessel），可为空，供航迹规则按类别筛选。
     * {@code archive}：是否写入数据服务保存；态势全球航迹只参与规则判断、不保存（数据量大，每分钟上万个点）。
     */
    record TrackPoint(String trackKey, String trackKind, Instant ts, double lat, double lng, Integer altitudeFt,
                      Double speedKt, Double headingDeg, String callsign, String squawk, Integer nacp, String source,
                      String sourceId, String category, boolean archive) implements Normalized {

        public TrackPoint(String trackKey, String trackKind, Instant ts, double lat, double lng, Integer altitudeFt,
                          Double speedKt, Double headingDeg, String callsign, String squawk, Integer nacp, String source,
                          String sourceId) {
            this(trackKey, trackKind, ts, lat, lng, altitudeFt, speedKt, headingDeg, callsign, squawk, nacp, source, sourceId,
                    null, true);
        }
    }
}
