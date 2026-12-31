package com.basira.ntf.message;

import com.basira.ntf.domain.Category;
import com.basira.ntf.domain.NtfErrors;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 消息模板：程序自带默认模板（{@code ntf-templates_<语言>.properties}），系统管理员修改过的保存在 {@code ntf_template}。
 * 修改后其他实例最多 60 秒内生效。
 */
@Component
public class TemplateStore {

    public static final List<String> LOCALES = List.of("zh", "en", "ar");
    private static final Pattern VAR = Pattern.compile("\\{([a-z_][a-z0-9_]*)}");
    private static final Duration TTL = Duration.ofSeconds(60);

    public record Template(String title, String summary) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Map<String, Template> defaults = new LinkedHashMap<>();
    private volatile Map<String, Template> overrides = Map.of();
    private volatile Instant loadedAt = Instant.EPOCH;

    public TemplateStore(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
        for (String locale : LOCALES) {
            Properties p = new Properties();
            try (InputStream in = getClass().getClassLoader().getResourceAsStream("ntf-templates_" + locale + ".properties")) {
                if (in == null) {
                    throw new IllegalStateException("Missing ntf-templates_" + locale + ".properties");
                }
                p.load(new InputStreamReader(in, StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            for (Category c : Category.values()) {
                String title = p.getProperty(c.code() + ".title");
                if (title == null) {
                    throw new IllegalStateException("No " + locale + " template for " + c.code());
                }
                defaults.put(key(c.code(), locale), new Template(title, p.getProperty(c.code() + ".summary")));
            }
        }
    }

    public Template get(Category category, String locale) {
        String loc = LOCALES.contains(locale) ? locale : "zh";
        Template t = currentOverrides().get(key(category.code(), loc));
        return t != null ? t : defaults.get(key(category.code(), loc));
    }

    /** 渲染标题和摘要。缺少的变量显示为空。 */
    public Template render(Category category, String locale, Map<String, ?> params) {
        Template t = get(category, locale);
        return new Template(fill(t.title(), params), t.summary() == null ? null : fill(t.summary(), params));
    }

    static String fill(String template, Map<String, ?> params) {
        Matcher m = VAR.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            Object v = params == null ? null : params.get(m.group(1));
            m.appendReplacement(sb, Matcher.quoteReplacement(v == null ? "" : v.toString()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** 管理台使用：所有类型、语言的当前模板，标明是否被修改过。 */
    public List<Map<String, Object>> list() {
        Map<String, Template> o = currentOverrides();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Category c : Category.values()) {
            for (String loc : LOCALES) {
                Template t = get(c, loc);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("category", c.code());
                row.put("locale", loc);
                row.put("title", t.title());
                row.put("summary", t.summary());
                row.put("customized", o.containsKey(key(c.code(), loc)));
                row.put("default_title", defaults.get(key(c.code(), loc)).title());
                out.add(row);
            }
        }
        return out;
    }

    /** 修改模板；title 为空表示恢复默认。 */
    @Transactional
    public void put(String categoryCode, String locale, String title, String summary, String actor) {
        Category c = Category.fromCode(categoryCode)
                .orElseThrow(() -> new BasiraException(com.basira.sdk.core.error.SdkErrors.VALIDATION,
                        Msg.of("ntf.template.unknown", categoryCode)));
        if (!LOCALES.contains(locale)) {
            throw new BasiraException(NtfErrors.BAD_PREFERENCE, Msg.of("ntf.pref.locale"));
        }
        if (title == null) {
            jdbc.update("DELETE FROM ntf_template WHERE category = ? AND locale = ?", c.code(), locale);
        } else {
            if (title.isBlank()) {
                throw new BasiraException(com.basira.sdk.core.error.SdkErrors.VALIDATION, Msg.of("ntf.template.title"));
            }
            jdbc.update("""
                    INSERT INTO ntf_template (category, locale, title, summary, version, updated_by, updated_at)
                    VALUES (?, ?, ?, ?, 1, ?, ?)
                    ON CONFLICT (category, locale) DO UPDATE SET title = EXCLUDED.title, summary = EXCLUDED.summary,
                      version = ntf_template.version + 1, updated_by = EXCLUDED.updated_by, updated_at = EXCLUDED.updated_at""",
                    c.code(), locale, title.strip(), summary == null || summary.isBlank() ? null : summary.strip(), actor,
                    Timestamp.from(clock.instant()));
        }
        loadedAt = Instant.EPOCH;
    }

    private Map<String, Template> currentOverrides() {
        Instant now = clock.instant();
        if (now.isAfter(loadedAt.plus(TTL))) {
            Map<String, Template> m = new LinkedHashMap<>();
            jdbc.query("SELECT category, locale, title, summary FROM ntf_template",
                    rs -> {
                        m.put(key(rs.getString(1), rs.getString(2)), new Template(rs.getString(3), rs.getString(4)));
                    });
            overrides = Map.copyOf(m);
            loadedAt = now;
        }
        return overrides;
    }

    private static String key(String category, String locale) {
        return category + "|" + locale;
    }
}
