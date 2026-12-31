package com.basira.source.adapter;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

/** 适配器运行时可用的信息和工具。 */
public interface SourceContext {

    record Area(String id, String name, double lat, double lng, int radiusKm) {
    }

    String sourceId();

    String sourceName();

    JsonNode config();

    /** 适用于本信源的启用中的采集区域。 */
    List<Area> areas();

    /** 受出口域名、限速约束的 HTTP 客户端。 */
    EgressHttp http();

    /** 按凭据引用读取的凭据（不要写日志）。没有配置时为空。 */
    Optional<String> credential();

    Clock clock();
}
