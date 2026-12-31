package com.basira.ntf.domain;

import java.util.Locale;

/** 消息级别，从低到高。 */
public enum Level {
    INFO, NORMAL, IMPORTANT, CRITICAL;

    public boolean atLeast(Level other) {
        return compareTo(other) >= 0;
    }

    /** 告警级别（low/medium/high/critical）到消息级别。 */
    public static Level ofSeverity(Object severity) {
        String s = severity == null ? "" : severity.toString().toLowerCase(Locale.ROOT);
        return switch (s) {
            case "critical", "emergency" -> CRITICAL;
            case "high", "important", "down", "offline" -> IMPORTANT;
            case "low", "info", "up", "online", "maintenance", "unknown" -> INFO;
            default -> NORMAL;
        };
    }
}
