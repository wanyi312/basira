package com.basira.ntf.message;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.Level;
import java.util.Map;

/**
 * 待发送的一条消息。
 *
 * @param params      模板变量（只放标题、名称等，不放敏感正文）
 * @param target      跳转目标，如 {@code {"kind":"approval","id":"APV-1"}}
 * @param sourceEvent 来源事件 ID
 */
public record Notification(Category category, Level level, Map<String, Object> params, Map<String, Object> target,
                           String sourceEvent) {

    public Notification {
        params = params == null ? Map.of() : Map.copyOf(params);
        target = target == null ? null : Map.copyOf(target);
        level = level == null ? category.defaultLevel() : level;
    }

    public static Notification of(Category category, Map<String, Object> params, Map<String, Object> target,
                                  String sourceEvent) {
        return new Notification(category, null, params, target, sourceEvent);
    }
}
