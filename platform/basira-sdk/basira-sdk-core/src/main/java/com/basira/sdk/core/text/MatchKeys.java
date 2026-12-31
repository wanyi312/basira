package com.basira.sdk.core.text;

import java.text.Normalizer;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 实体匹配键的归一化规则。模型引擎生成提及的匹配键、数据/知识服务生成实体的匹配键，都必须使用这里的同一套规则，
 * 否则同一个名字会因为写法不同（全角、大小写、标点、阿拉伯文元音符号）而匹配不上。
 *
 * <ul>
 *   <li>名称键：{@code n:<归一化名称>}</li>
 *   <li>识别码键：{@code id:<类型>:<规范化识别码>}，例如 {@code id:mmsi:412345678}</li>
 * </ul>
 */
public final class MatchKeys {

    /** 阿拉伯文元音符号（harakat）、上标 alef，以及延长符 tatweel。 */
    private static final Pattern ARABIC_MARKS = Pattern.compile("[\\u064B-\\u065F\\u0670\\u0640]");
    /** 组合附加符号（NFKD 拆出来的重音等）。 */
    private static final Pattern COMBINING = Pattern.compile("\\p{M}+");
    /** 保留各文字的字母和数字，其余（空白、标点、符号）全部去掉。 */
    private static final Pattern NON_ALNUM = Pattern.compile("[^\\p{L}\\p{N}]+");
    private static final Pattern IDENTIFIER_TYPE = Pattern.compile("[a-z0-9_]{2,16}");

    private MatchKeys() {
    }

    /** 名称归一化：兼容分解 → 去附加符号 → 小写 → 去空白和标点。返回空字符串表示没有可匹配的内容。 */
    public static String normalizeName(String name) {
        if (name == null) {
            return "";
        }
        String s = Normalizer.normalize(name, Normalizer.Form.NFKD);
        s = ARABIC_MARKS.matcher(s).replaceAll("");
        s = COMBINING.matcher(s).replaceAll("");
        s = s.toLowerCase(Locale.ROOT);
        s = NON_ALNUM.matcher(s).replaceAll("");
        return Normalizer.normalize(s, Normalizer.Form.NFC);
    }

    /** 识别码归一化：大写，去掉空白、连字符和点，例如 {@code "ira 6521"} → {@code "IRA6521"}。 */
    public static String normalizeIdentifier(String value) {
        if (value == null) {
            return "";
        }
        String s = Normalizer.normalize(value, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
        return s.replaceAll("[\\s\\-._]+", "");
    }

    public static String nameKey(String name) {
        String n = normalizeName(name);
        return n.isEmpty() ? null : "n:" + n;
    }

    public static String identifierKey(String type, String value) {
        Objects.requireNonNull(type, "type");
        String t = type.toLowerCase(Locale.ROOT);
        if (!IDENTIFIER_TYPE.matcher(t).matches()) {
            throw new IllegalArgumentException("Bad identifier type: " + type);
        }
        String v = normalizeIdentifier(value);
        return v.isEmpty() ? null : "id:" + t + ":" + v;
    }

    /**
     * 计算一个实体或提及的全部匹配键。
     *
     * @param label       主名称
     * @param aliases     别名，可为空
     * @param identifiers 识别码，键为类型（callsign、mmsi、icao24……），可为空
     */
    public static Set<String> keys(String label, Collection<String> aliases, Map<String, String> identifiers) {
        Set<String> keys = new LinkedHashSet<>();
        addIfPresent(keys, nameKey(label));
        if (aliases != null) {
            aliases.forEach(a -> addIfPresent(keys, nameKey(a)));
        }
        if (identifiers != null) {
            identifiers.forEach((type, value) -> addIfPresent(keys, identifierKey(type, value)));
        }
        return keys;
    }

    private static void addIfPresent(Set<String> keys, String key) {
        if (key != null) {
            keys.add(key);
        }
    }
}
