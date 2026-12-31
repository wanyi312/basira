package com.basira.source.adapter;

import java.util.List;

/**
 * 信源适配器（《信源服务详细设计》2.1）。一个适配器实现一种信源协议；调度、检查点、限速、退避、出口控制、
 * 去重、健康状态由采集框架统一处理，适配器只负责“取数据”和“转成统一格式”。
 * <p>
 * 适配器必须通过 {@link SourceContext#http()} 访问外网（受出口域名、限速约束），不能自己建 HTTP 客户端。
 * 取不到数据时抛出异常，<b>绝不返回模拟数据</b>。
 */
public interface SourceAdapter {

    /** 适配器实现名，对应 {@code src_source.adapter}。 */
    String name();

    /** 适用的信源类型（news、adsb……）。 */
    String type();

    AdapterMode mode();

    /** POLL、BATCH：取一轮数据。{@code checkpoint} 是上次保存的检查点（按 scope）。STREAM 适配器不调用。 */
    default FetchResult fetch(SourceContext ctx, Checkpoints checkpoint) throws Exception {
        throw new UnsupportedOperationException(name() + " is a streaming adapter");
    }

    /**
     * STREAM：建立连接并开始接收，每条原始记录交给 {@code sink}（在网络线程上调用）。连接失败时抛出异常。
     * 检查点对流式信源通常没有意义（实时推送不能回放），可以忽略。
     */
    default StreamSession open(SourceContext ctx, Checkpoints checkpoint, java.util.function.Consumer<RawRecord> sink)
            throws Exception {
        throw new UnsupportedOperationException(name() + " is not a streaming adapter");
    }

    /** 原始记录 → 归一化条目。格式错误抛出异常，计为“解析失败”。 */
    List<Normalized> normalize(SourceContext ctx, RawRecord raw);

    /** 按需搜索（{@link AdapterMode#ON_DEMAND}）：最多返回 limit 条文本结果。 */
    default List<Normalized.TextItem> search(SourceContext ctx, String query, int limit) throws Exception {
        throw new UnsupportedOperationException(name() + " does not support on-demand search");
    }

    /** 主动探测信源是否可用（不采集数据）。 */
    HealthProbe probe(SourceContext ctx);

    /** 校验信源配置（{@code src_source.config}）；不合法时返回原因。 */
    /**
     * 补全一条新的文本条目（如抓取新闻原网页的全文和配图）。只对去重后确定要入库的条目调用，重复条目不会触发额外的请求；
     * 去重用的指纹按补全前的条目计算。失败时返回原条目，不影响入库。默认不补全。
     */
    default Normalized.TextItem enrich(SourceContext ctx, Normalized.TextItem item) {
        return item;
    }

    default List<String> validateConfig(com.fasterxml.jackson.databind.JsonNode config) {
        return List.of();
    }
}
