package com.basira.sdk.core.error;

import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 错误信息的多语言文本（中文、英文、阿拉伯文）。
 *
 * <p>文本从类路径上所有的 {@code META-INF/basira/messages_<语言>.properties} 合并加载（UTF-8），每个模块、每个服务
 * 各自提供一份。查找规则：
 * <ul>
 *   <li>错误码：键为错误码本身（如 {@code IAM-AUTH-0010}）；找不到时使用 {@link ErrorCode#message()}（中文）。</li>
 *   <li>说明（{@link Msg}）：先找请求的语言，再找中文，最后返回消息键本身。</li>
 * </ul>
 */
public final class ErrorMessages {

    private static final Logger log = LoggerFactory.getLogger(ErrorMessages.class);

    public static final String ZH = "zh";
    public static final String EN = "en";
    public static final String AR = "ar";
    /** 支持的语言，第一个为默认语言。 */
    public static final List<String> LANGUAGES = List.of(ZH, EN, AR);

    static final String RESOURCE = "META-INF/basira/messages_%s.properties";

    /** 多条说明的连接方式：中文说明不带句号，用分号连接；英文、阿拉伯文说明是完整的句子，用空格连接。 */
    private static final Map<String, String> SEPARATORS = Map.of(ZH, "；", EN, " ", AR, " ");

    private static volatile ErrorMessages shared;

    private final Map<String, Map<String, String>> bundles;

    private ErrorMessages(Map<String, Map<String, String>> bundles) {
        this.bundles = bundles;
    }

    /** 进程内共用的实例，第一次使用时从类路径加载。 */
    public static ErrorMessages shared() {
        ErrorMessages m = shared;
        if (m == null) {
            synchronized (ErrorMessages.class) {
                if (shared == null) {
                    ClassLoader cl = Thread.currentThread().getContextClassLoader();
                    shared = load(cl != null ? cl : ErrorMessages.class.getClassLoader());
                }
                m = shared;
            }
        }
        return m;
    }

    public static ErrorMessages load(ClassLoader cl) {
        Map<String, Map<String, String>> bundles = new HashMap<>();
        for (String lang : LANGUAGES) {
            Map<String, String> merged = new HashMap<>();
            try {
                Enumeration<URL> urls = cl.getResources(RESOURCE.formatted(lang));
                while (urls.hasMoreElements()) {
                    URL url = urls.nextElement();
                    Properties p = new Properties();
                    try (Reader r = new InputStreamReader(url.openStream(), StandardCharsets.UTF_8)) {
                        p.load(r);
                    }
                    for (String k : p.stringPropertyNames()) {
                        String prev = merged.putIfAbsent(k, p.getProperty(k));
                        if (prev != null && !prev.equals(p.getProperty(k))) {
                            log.warn("Duplicate message key {} ({}) in {}, keeping the first one", k, lang, url);
                        }
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("Cannot load error messages for " + lang, e);
            }
            bundles.put(lang, Collections.unmodifiableMap(merged));
        }
        return new ErrorMessages(Collections.unmodifiableMap(bundles));
    }

    /**
     * 从 {@code Accept-Language} 中选出第一个支持的语言；没有时返回默认语言（中文）。
     * {@code zh-CN}、{@code ar-SA} 等带地区的写法按语言部分匹配。
     */
    public static String resolveLanguage(String acceptLanguage) {
        if (acceptLanguage == null || acceptLanguage.isBlank()) {
            return ZH;
        }
        try {
            for (Locale.LanguageRange range : Locale.LanguageRange.parse(acceptLanguage)) {
                if (range.getWeight() <= 0) {
                    continue;
                }
                String lang = range.getRange().split("-")[0].toLowerCase(Locale.ROOT);
                if (LANGUAGES.contains(lang)) {
                    return lang;
                }
            }
        } catch (IllegalArgumentException ignored) {
            // 格式错误的请求头按默认语言处理
        }
        return ZH;
    }

    public String message(ErrorCode code, String lang) {
        String text = bundle(lang).get(code.code());
        return text != null ? text : code.message();
    }

    public String render(Msg msg, String lang) {
        String pattern = bundle(lang).get(msg.key());
        if (pattern == null) {
            pattern = bundle(ZH).getOrDefault(msg.key(), msg.key());
        }
        return format(pattern, msg.args());
    }

    /** 异常面向用户的说明：有具体说明时显示说明（多条用该语言的分隔符连接），否则显示错误码的文本。 */
    public String describe(ErrorCode code, List<Msg> reasons, String lang) {
        lang = LANGUAGES.contains(lang) ? lang : ZH;
        if (reasons == null || reasons.isEmpty()) {
            return message(code, lang);
        }
        List<String> parts = new ArrayList<>(reasons.size());
        for (Msg m : reasons) {
            parts.add(render(m, lang));
        }
        return String.join(SEPARATORS.get(lang), parts);
    }

    /**
     * 检查翻译是否完整，供各服务在测试中调用。
     *
     * @param codes 本服务定义的错误码
     * @return 缺少的条目，形如 {@code en:IAM-AUTH-0010}；为空表示完整
     */
    public Set<String> missingTranslations(Collection<ErrorCode> codes) {
        Set<String> missing = new TreeSet<>();
        for (String lang : LANGUAGES) {
            if (ZH.equals(lang)) {
                continue;
            }
            for (ErrorCode c : codes) {
                if (!bundle(lang).containsKey(c.code())) {
                    missing.add(lang + ":" + c.code());
                }
            }
            for (String key : bundle(ZH).keySet()) {
                if (!bundle(lang).containsKey(key)) {
                    missing.add(lang + ":" + key);
                }
            }
        }
        return missing;
    }

    /** 也检查某个键在中文中存在（代码中引用了键，但忘了写文本）。 */
    public boolean has(String key) {
        return bundle(ZH).containsKey(key);
    }

    /** 列出一个类中定义的全部 {@code public static final ErrorCode} 常量。 */
    public static List<ErrorCode> codesOf(Class<?> holder) {
        List<ErrorCode> list = new ArrayList<>();
        for (Field f : holder.getDeclaredFields()) {
            int mod = f.getModifiers();
            if (Modifier.isStatic(mod) && Modifier.isPublic(mod) && f.getType() == ErrorCode.class) {
                try {
                    list.add((ErrorCode) f.get(null));
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
        }
        return list;
    }

    private Map<String, String> bundle(String lang) {
        return bundles.getOrDefault(lang, bundles.get(ZH));
    }

    /** 只做 {@code {n}} 替换，不使用 MessageFormat：英文文本中的撇号不需要转义，数字也不会被本地化。 */
    static String format(String pattern, List<Object> args) {
        if (args.isEmpty() || pattern.indexOf('{') < 0) {
            return pattern;
        }
        StringBuilder sb = new StringBuilder(pattern.length() + 16);
        int i = 0;
        while (i < pattern.length()) {
            char c = pattern.charAt(i);
            int close = c == '{' ? pattern.indexOf('}', i) : -1;
            if (close > i + 1) {
                String idx = pattern.substring(i + 1, close);
                if (idx.chars().allMatch(Character::isDigit)) {
                    int n = Integer.parseInt(idx);
                    if (n < args.size()) {
                        sb.append(args.get(n));
                        i = close + 1;
                        continue;
                    }
                }
            }
            sb.append(c);
            i++;
        }
        return sb.toString();
    }
}
