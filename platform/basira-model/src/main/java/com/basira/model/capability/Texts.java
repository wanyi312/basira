package com.basira.model.capability;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** 文本处理：分段、按文字判断语种、语种编码归一。 */
public final class Texts {

    public static final int SEGMENT_CHARS = 1500;
    public static final int MAX_SEGMENTS = 400;

    private static final Pattern TAGS = Pattern.compile("(?is)<(script|style)[^>]*>.*?</\\1>|<[^>]+>");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n\\s*\\n");
    private static final Map<String, String> LANG_NAMES = Map.ofEntries(
            Map.entry("arabic", "ar"), Map.entry("english", "en"), Map.entry("russian", "ru"), Map.entry("chinese", "zh"),
            Map.entry("mandarin", "zh"), Map.entry("persian", "fa"), Map.entry("farsi", "fa"), Map.entry("french", "fr"),
            Map.entry("hebrew", "he"), Map.entry("turkish", "tr"), Map.entry("ukrainian", "uk"));

    private Texts() {
    }

    public static String stripHtml(String html) {
        String s = TAGS.matcher(html).replaceAll(" ");
        return s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'");
    }

    /** 按段落切分，过长的段落按句子边界（或硬切）切成不超过 {@link #SEGMENT_CHARS} 的段。 */
    /**
     * 采集服务保存的文本记录（{@code {"title", "body", "captured_at", "raw"}}）转为“标题 + 空行 + 正文”。
     * 正文为空时（早期采集的 RSS 条目只把摘要留在原始字段里），依次取原始字段的 content、summary、description（去掉 HTML）。
     * 不是这种结构时返回 null，调用方按原文处理。
     */
    public static String textRecord(String jsonText, com.fasterxml.jackson.databind.ObjectMapper json) {
        com.fasterxml.jackson.databind.JsonNode n;
        try {
            n = json.readTree(jsonText);
        } catch (java.io.IOException e) {
            return null;
        }
        if (n == null || !n.isObject() || !n.has("title") || !(n.has("body") || n.has("raw"))) {
            return null;
        }
        String title = n.path("title").asText("").strip();
        String body = n.path("body").asText("").strip();
        com.fasterxml.jackson.databind.JsonNode raw = n.path("raw");
        for (String k : List.of("content", "summary", "description")) {
            if (!body.isEmpty()) {
                break;
            }
            if (raw.path(k).isTextual()) {
                body = stripHtml(raw.path(k).asText()).strip();
            }
        }
        if (!title.isEmpty() && body.startsWith(title)) {
            body = body.substring(title.length()).strip();
        }
        return title.isEmpty() ? body : body.isEmpty() ? title : title + "\n\n" + body;
    }

    public static List<Map<String, Object>> segment(String text) {
        List<Map<String, Object>> out = new ArrayList<>();
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n');
        for (String para : BLANK_LINES.split(normalized)) {
            String p = para.strip();
            while (!p.isEmpty() && out.size() < MAX_SEGMENTS) {
                int cut = p.length() <= SEGMENT_CHARS ? p.length() : lastBoundary(p, SEGMENT_CHARS);
                String piece = p.substring(0, cut).strip();
                p = p.substring(cut).strip();
                if (!piece.isEmpty()) {
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("seq", out.size());
                    s.put("text", piece);
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static int lastBoundary(String s, int max) {
        for (int i = max; i > max / 2; i--) {
            char c = s.charAt(i - 1);
            if (c == '.' || c == '!' || c == '?' || c == '。' || c == '؟' || c == '！' || c == '？' || c == '\n') {
                return i;
            }
        }
        for (int i = max; i > max / 2; i--) {
            if (Character.isWhitespace(s.charAt(i - 1))) {
                return i;
            }
        }
        return max;
    }

    /** 乌尔都文特有的字母：ٹ ڈ ڑ ں ے。 */
    private static final String URDU_LETTERS = "\u0679\u0688\u0691\u06BA\u06D2";
    /** 波斯文（乌尔都文也用）而阿拉伯文不用的字母：پ چ ژ گ ک ی。 */
    private static final String SERBIAN_LETTERS = "ђјљњћџЂЈЉЊЋЏ";
    private static final String MACEDONIAN_LETTERS = "ѓќѕЃЌЅ";
    private static final String UKRAINIAN_LETTERS = "єіїґЄІЇҐ";
    private static final String RUSSIAN_LETTERS = "ыэъёЫЭЪЁ";
    private static final String PERSIAN_LETTERS = "\u067E\u0686\u0698\u06AF\u06A9\u06CC";

    /**
     * 按文字判断语种：汉字 zh、西里尔文 ru、希伯来文 he、拉丁文 en；阿拉伯字母再按特有字母细分为乌尔都文 ur、波斯文 fa、阿拉伯文 ar
     * （评审 Z45）。同一文字体系内无法区分的语种（如法语和英语、乌克兰语和俄语）只能给出该体系的代表语种，
     * 所以有声明语种时以声明为准（见 {@link #sameScript}）。字母太少时返回 null。
     */
    public static String detectScript(String text) {
        int ar = 0;
        int cy = 0;
        int han = 0;
        int lat = 0;
        int he = 0;
        int urdu = 0;
        int persian = 0;
        int serbian = 0;
        int macedonian = 0;
        int ukrainian = 0;
        int russian = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) {
                continue;
            }
            Character.UnicodeScript sc = Character.UnicodeScript.of(cp);
            switch (sc) {
                case ARABIC -> {
                    ar++;
                    if (URDU_LETTERS.indexOf(cp) >= 0) {
                        urdu++;
                    } else if (PERSIAN_LETTERS.indexOf(cp) >= 0) {
                        persian++;
                    }
                }
                case CYRILLIC -> {
                    cy++;
                    if (SERBIAN_LETTERS.indexOf(cp) >= 0) {
                        serbian++;
                    } else if (MACEDONIAN_LETTERS.indexOf(cp) >= 0) {
                        macedonian++;
                    } else if (UKRAINIAN_LETTERS.indexOf(cp) >= 0) {
                        ukrainian++;
                    } else if (RUSSIAN_LETTERS.indexOf(cp) >= 0) {
                        russian++;
                    }
                }
                case HAN -> han += 2; // 一个汉字信息量约等于几个字母
                case LATIN -> lat++;
                case HEBREW -> he++;
                default -> { }
            }
        }
        int total = ar + cy + han + lat + he;
        if (total < 3) {
            return null;
        }
        int max = Math.max(Math.max(Math.max(ar, cy), Math.max(han, lat)), he);
        if (max == han) {
            return "zh";
        }
        if (max == ar) {
            // 特有字母至少 2 个且占阿拉伯字母的 1% 以上，避免个别外来词误判
            int min = Math.max(2, ar / 100);
            if (urdu >= min) {
                return "ur";
            }
            if (persian + urdu >= min) {
                return "fa";
            }
            return "ar";
        }
        if (max == cy) {
            // 西里尔字母各语种的特有字母（俄语特有字母 ы э ъ ё 出现时不改判）：塞尔维亚语 ђ ј љ њ ћ џ，
            // 马其顿语另有 ѓ ќ ѕ，乌克兰语 є і ї ґ。都没有时无法区分，按俄语
            if (russian == 0) {
                if (macedonian > 0) {
                    return "mk";
                }
                if (serbian > 0) {
                    return "sr";
                }
                if (ukrainian > 0) {
                    return "uk";
                }
            }
            return "ru";
        }
        if (max == he) {
            return "he";
        }
        return "en";
    }

    /** 各文字体系的语种（ISO 639-1/3），用于判断声明语种与识别结果是否属于同一文字体系。 */
    private static final Map<String, String> SCRIPT_OF = scriptOf();

    private static Map<String, String> scriptOf() {
        Map<String, String> m = new java.util.HashMap<>();
        for (String l : List.of("ar", "fa", "ur", "ps", "ku", "sd", "ug")) {
            m.put(l, "ARABIC");
        }
        for (String l : List.of("ru", "uk", "bg", "sr", "mk", "be", "kk", "ky", "tg", "mn")) {
            m.put(l, "CYRILLIC");
        }
        for (String l : List.of("zh", "ja")) {
            m.put(l, "HAN");
        }
        for (String l : List.of("he", "yi")) {
            m.put(l, "HEBREW");
        }
        return Map.copyOf(m);
    }

    /** 语种所属文字体系；未列出的按拉丁文。 */
    public static String scriptOf(String lang) {
        return lang == null ? null : SCRIPT_OF.getOrDefault(lang, "LATIN");
    }

    /** 两个语种是否属于同一文字体系。 */
    public static boolean sameScript(String a, String b) {
        return a != null && b != null && scriptOf(a).equals(scriptOf(b));
    }

    /** 语种归一为 ISO 639-1 小写编码；无法识别时返回 null。 */
    public static String normalizeLang(String lang) {
        if (lang == null || lang.isBlank()) {
            return null;
        }
        String l = lang.strip().toLowerCase(Locale.ROOT);
        if (LANG_NAMES.containsKey(l)) {
            return LANG_NAMES.get(l);
        }
        int dash = l.indexOf('-') > 0 ? l.indexOf('-') : l.indexOf('_');
        if (dash > 0) {
            l = l.substring(0, dash);
        }
        return l.matches("[a-z]{2,3}") ? l : null;
    }
}
