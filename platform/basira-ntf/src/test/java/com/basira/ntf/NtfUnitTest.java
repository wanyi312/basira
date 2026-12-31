package com.basira.ntf;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.Level;
import com.basira.ntf.pref.Preference;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

class NtfUnitTest {

    @Test
    void quietHoursMayCrossMidnight() {
        var night = new Preference.QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), ZoneId.of("Asia/Riyadh"));
        assertThat(night.contains(Instant.parse("2026-12-15T20:30:00Z"))).isTrue();  // 23:30 本地
        assertThat(night.contains(Instant.parse("2026-12-15T03:59:00Z"))).isTrue();  // 06:59
        assertThat(night.contains(Instant.parse("2026-12-15T04:00:00Z"))).isFalse(); // 07:00
        var day = new Preference.QuietHours(LocalTime.of(12, 0), LocalTime.of(13, 0), ZoneId.of("UTC"));
        assertThat(day.contains(Instant.parse("2026-12-15T12:30:00Z"))).isTrue();
        assertThat(day.contains(Instant.parse("2026-12-15T13:00:00Z"))).isFalse();
    }

    @Test
    void mandatoryCategoriesAndCriticalLevelAlwaysPush() {
        Instant night = Instant.parse("2026-12-15T23:00:00Z");
        var p = new Preference("A", "zh", Set.of("task_done", "alert_new"),
                new Preference.QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0), ZoneId.of("UTC")));
        assertThat(p.shouldPush(Category.TASK_DONE, Level.NORMAL, Instant.parse("2026-12-15T10:00:00Z"))).isFalse();
        assertThat(p.shouldPush(Category.ALERT_NEW, Level.CRITICAL, night)).isTrue();
        assertThat(p.shouldPush(Category.APPROVAL_TODO, Level.NORMAL, night)).isEqualTo(!Category.APPROVAL_TODO.closable());
        assertThat(p.shouldPush(Category.ALERT_SLA, Level.NORMAL, night)).isTrue();      // 不可关闭的类型
        assertThat(p.shouldPush(Category.TASK_FAILED, Level.IMPORTANT, night)).isTrue();  // 免打扰时段内重要级别照常推送
        assertThat(p.shouldPush(Category.TASK_FAILED, Level.NORMAL, night)).isFalse();
        assertThat(Category.APPROVAL_TODO.closable()).isFalse();
    }

    @Test
    void everyCategoryHasATemplateInEveryLanguage() throws Exception {
        for (String lang : new String[] {"zh", "en", "ar"}) {
            Properties p = new Properties();
            try (InputStream in = getClass().getResourceAsStream("/ntf-templates_" + lang + ".properties")) {
                p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            }
            for (Category c : Category.values()) {
                assertThat(p.getProperty(c.code() + ".title")).as(lang + " " + c).isNotBlank();
                assertThat(Category.fromCode(c.code())).contains(c);
            }
        }
    }
}
