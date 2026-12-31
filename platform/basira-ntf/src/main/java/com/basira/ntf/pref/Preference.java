package com.basira.ntf.pref;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.Level;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Set;

/**
 * 用户的通知偏好（《通知交付服务详细设计》第 7 章）。
 *
 * @param quietHours 免打扰时段，为空表示不设置
 */
public record Preference(String accountId, String locale, Set<String> muted, QuietHours quietHours) {

    public static final String DEFAULT_LOCALE = "zh";

    public record QuietHours(LocalTime start, LocalTime end, ZoneId zone) {

        /** 时段可以跨午夜，如 22:00-07:00。 */
        public boolean contains(Instant at) {
            LocalTime t = at.atZone(zone).toLocalTime();
            return start.isBefore(end) ? !t.isBefore(start) && t.isBefore(end) : !t.isBefore(start) || t.isBefore(end);
        }
    }

    public static Preference defaults(String accountId) {
        return new Preference(accountId, DEFAULT_LOCALE, Set.of(), null);
    }

    /** 是否实时推送；不推送的消息仍保存在消息列表中。 */
    public boolean shouldPush(Category category, Level level, Instant now) {
        if (!category.closable() || level == Level.CRITICAL) {
            return true;
        }
        if (muted.contains(category.code())) {
            return false;
        }
        return quietHours == null || level.atLeast(Level.IMPORTANT) || !quietHours.contains(now);
    }
}
