package com.basira.sdk.context.log;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.classic.spi.ThrowableProxyUtil;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.log.LogMasker;
import java.time.Instant;
import java.util.Map;
import org.springframework.boot.logging.structured.StructuredLogFormatter;

/**
 * JSON 日志（每行一个对象），供日志平台采集。启用方式：
 * {@code LOGGING_STRUCTURED_FORMAT_CONSOLE=com.basira.sdk.context.log.BasiraJsonLogFormatter}（Helm 中已配置）。
 * 字段：{@code @timestamp level logger thread message trace_id actor_id org_id service exception}；
 * 请求上下文取自当前线程（与业务代码同一线程写日志）；消息和异常文本经 {@link LogMasker} 脱敏。
 */
public class BasiraJsonLogFormatter implements StructuredLogFormatter<ILoggingEvent> {

    private final String service;

    public BasiraJsonLogFormatter(org.springframework.core.env.Environment env) {
        this.service = env.getProperty("spring.application.name", "");
    }

    @Override
    public String format(ILoggingEvent event) {
        StringBuilder sb = new StringBuilder(256).append('{');
        field(sb, "@timestamp", Instant.ofEpochMilli(event.getTimeStamp()).toString(), true);
        field(sb, "level", event.getLevel().toString(), false);
        field(sb, "service", service, false);
        field(sb, "logger", event.getLoggerName(), false);
        field(sb, "thread", event.getThreadName(), false);
        BasiraContext ctx = ContextHolder.current().orElse(null);
        Map<String, String> mdc = event.getMDCPropertyMap();
        String trace = ctx != null ? ctx.traceId() : mdc == null ? null : mdc.get("trace_id");
        if (trace != null) {
            field(sb, "trace_id", trace, false);
        }
        if (ctx != null) {
            field(sb, "actor_id", ctx.actorId(), false);
            field(sb, "org_id", ctx.orgId(), false);
        }
        field(sb, "message", LogMasker.mask(event.getFormattedMessage()), false);
        IThrowableProxy t = event.getThrowableProxy();
        if (t != null) {
            field(sb, "exception", LogMasker.mask(ThrowableProxyUtil.asString(t)), false);
        }
        return sb.append("}\n").toString();
    }

    private static void field(StringBuilder sb, String name, String value, boolean first) {
        if (!first) {
            sb.append(',');
        }
        sb.append('"').append(name).append("\":");
        if (value == null) {
            sb.append("null");
            return;
        }
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }
}
