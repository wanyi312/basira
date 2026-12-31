package com.basira.data.event;

/** 本服务发出的事件（《数据知识服务详细设计》第 7 章），都在主题 {@code data.events} 上。 */
public final class DataEvents {

    public static final String TOPIC = "data.events";

    private DataEvents() {
    }
}
