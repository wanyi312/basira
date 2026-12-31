package com.basira.source.adapter;

public enum AdapterMode {
    POLL, STREAM, BATCH,
    /** 按需：不定时采集，只在分析员发起搜索时调用（{@link SourceAdapter#search}）。 */
    ON_DEMAND
}
