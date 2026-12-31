package com.basira.model.copilot;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * AI 研判摘要的结果解析和确定性校验（doc/融合研判工作台与AI研判摘要设计.md 2.4、2.5）。不调用模型。
 */
public final class Brief {

    /** 固定章节标记，顺序即输出顺序。 */
    public static final List<String> SECTIONS = List.of("BLUF", "KEY_JUDGMENTS", "EVIDENCE", "COUNTER", "ALTERNATIVES", "GAPS");

    /** ICD 203 七级可能性用语，从高到低。 */
    public static final Map<String, List<String>> LIKELIHOOD = Map.of(
            "zh", List.of("几乎肯定", "很可能", "可能", "大致相当", "不太可能", "很不可能", "几乎不可能"),
            "en", List.of("almost certainly", "very likely", "likely", "roughly even chance", "unlikely", "very unlikely",
                    "almost no chance"),
            "ar", List.of("شبه مؤكد", "مرجح جدًا", "مرجح", "احتمال متساوٍ تقريبًا", "غير مرجح", "غير مرجح جدًا", "شبه مستحيل"));

    /** 含义明确的常见近义说法，按标准用语记录、不警告；其他自造说法仍然警告。 */
    static final Map<String, String> SYNONYMS = Map.ofEntries(
            Map.entry("几乎可以肯定", "几乎肯定"), Map.entry("几乎确定", "几乎肯定"), Map.entry("基本肯定", "几乎肯定"),
            Map.entry("非常可能", "很可能"), Map.entry("极有可能", "很可能"), Map.entry("极可能", "很可能"),
            Map.entry("大致均等机会", "大致相当"), Map.entry("大致均等", "大致相当"), Map.entry("可能性大致相当", "大致相当"),
            Map.entry("非常不可能", "很不可能"), Map.entry("极不可能", "很不可能"),
            Map.entry("almost certain", "almost certainly"), Map.entry("nearly certain", "almost certainly"),
            Map.entry("highly likely", "very likely"), Map.entry("highly unlikely", "very unlikely"),
            Map.entry("roughly even odds", "roughly even chance"), Map.entry("even chance", "roughly even chance"));

    public static final String KEY_JUDGMENT_WITHOUT_CITATION = "KEY_JUDGMENT_WITHOUT_CITATION";
    public static final String UNKNOWN_LIKELIHOOD_TERM = "UNKNOWN_LIKELIHOOD_TERM";
    public static final String SECTION_PARSE_FAILED = "SECTION_PARSE_FAILED";
    public static final String STATUS_CLAIM = "STATUS_CLAIM";

    /** 描述可信状态的说法：资料并不可信时出现就警告（P1 的兜底，不删除内容）。 */
    static final List<String> STATUS_WORDS = List.of("已核实", "已确认", "已证实", "可提升", "应提升", "升级为可信",
            "verified", "confirmed", "can be promoted", "should be promoted", "upgraded to trusted",
            "تم التحقق", "تم تأكيد", "يمكن ترقيت");

    /** 拉丁文字的词要求词边界，并排除 not / never / un- 等否定（“unconfirmed”“not verified”不算）。 */
    private static final Pattern STATUS = Pattern.compile(String.join("|", STATUS_WORDS.stream()
            .map(w -> w.matches("[a-z ]+") ? "(?<![\\p{L}])(?<!not )(?<!never )(?<!n't )(?<!yet to be )" + Pattern.quote(w) + "(?![\\p{L}])"
                    : Pattern.quote(w)).toList()), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern MARKER = Pattern.compile("\\[\\[\\s*([A-Za-z][A-Za-z_ -]{1,30}?)\\s*]]");
    /** 模型常见的标记变体（英式拼写、单复数、大小写、空格）。 */
    private static final Map<String, String> MARKER_ALIASES = Map.of("KEY_JUDGEMENTS", "KEY_JUDGMENTS", "KEY_JUDGMENT", "KEY_JUDGMENTS",
            "KEY_JUDGEMENT", "KEY_JUDGMENTS", "ALTERNATIVE", "ALTERNATIVES", "GAP", "GAPS", "COUNTER_EVIDENCE", "COUNTER",
            "COUNTEREVIDENCE", "COUNTER", "BOTTOM_LINE", "BLUF");

    static String marker(String raw) {
        String k = raw.strip().toUpperCase(Locale.ROOT).replaceAll("[ -]+", "_");
        return MARKER_ALIASES.getOrDefault(k, k);
    }
    private static final Pattern ITEM = Pattern.compile("(?m)^\\s*(?:[-*•·]|\\d{1,2}[.)、])\\s*");
    private static final Pattern SENTENCE = Pattern.compile("[^.!?。！？؟\\n]+[.!?。！？؟]?");

    private Brief() {
    }

    /** 解析结果。 */
    public record Parsed(Map<String, Object> sections, List<String> warnings) {
    }

    /**
     * 解析章节并检查。{@code trusted}：可信层的对象或已核实结论对应的资料编号；{@code language} 决定可能性词表，其他语种三表都认。
     */
    public static Parsed parse(String text, String language, Set<String> trusted) {
        Set<String> warnings = new LinkedHashSet<>();
        Map<String, String> raw = split(text);
        Map<String, Object> sections = new LinkedHashMap<>();
        if (raw == null) {
            warnings.add(SECTION_PARSE_FAILED);
            sections.put("bluf", text.strip());
            sections.put("key_judgments", List.of());
            sections.put("evidence", "");
            sections.put("counter", "");
            sections.put("alternatives", "");
            sections.put("gaps", List.of());
        } else {
            sections.put("bluf", raw.getOrDefault("BLUF", ""));
            List<Map<String, Object>> judgments = new ArrayList<>();
            for (String item : items(raw.getOrDefault("KEY_JUDGMENTS", ""))) {
                Map<String, Object> j = new LinkedHashMap<>();
                List<String> cites = citations(item);
                String term = likelihood(item, language);
                j.put("text", item);
                j.put("likelihood", term);
                j.put("citations", cites);
                if (cites.isEmpty()) {
                    warnings.add(KEY_JUDGMENT_WITHOUT_CITATION);
                }
                if (term == null) {
                    warnings.add(UNKNOWN_LIKELIHOOD_TERM);
                }
                judgments.add(j);
            }
            sections.put("key_judgments", judgments);
            sections.put("evidence", raw.getOrDefault("EVIDENCE", ""));
            sections.put("counter", raw.getOrDefault("COUNTER", ""));
            sections.put("alternatives", raw.getOrDefault("ALTERNATIVES", ""));
            List<Map<String, Object>> gaps = new ArrayList<>();
            for (String item : items(raw.getOrDefault("GAPS", ""))) {
                Map<String, Object> g = new LinkedHashMap<>();
                int at = item.indexOf("=>");
                g.put("text", (at < 0 ? item : item.substring(0, at)).strip());
                g.put("suggestion", at < 0 ? null : item.substring(at + 2).strip());
                gaps.add(g);
            }
            sections.put("gaps", gaps);
            if (judgments.isEmpty() || String.valueOf(sections.get("bluf")).isBlank()) {
                warnings.add(SECTION_PARSE_FAILED);
            }
        }
        if (statusClaim(text, trusted)) {
            warnings.add(STATUS_CLAIM);
        }
        return new Parsed(sections, new ArrayList<>(warnings));
    }

    /** 按标记切分；一个标记都没有时返回 null。标记前的文字并入 BLUF。 */
    static Map<String, String> split(String text) {
        Matcher m = MARKER.matcher(text);
        Map<String, String> out = new LinkedHashMap<>();
        String current = null;
        int from = 0;
        String head = null;
        while (m.find()) {
            String name = marker(m.group(1));
            if (!SECTIONS.contains(name)) {
                continue;
            }
            String body = text.substring(from, m.start()).strip();
            if (current == null) {
                head = body;
            } else {
                out.merge(current, body, (a, b) -> a + "\n" + b);
            }
            current = name;
            from = m.end();
        }
        if (current == null) {
            return null;
        }
        out.merge(current, text.substring(from).strip(), (a, b) -> a + "\n" + b);
        if (head != null && !head.isBlank()) {
            out.merge("BLUF", head, (a, b) -> b + "\n" + a);
        }
        return out;
    }

    /** 列表项：按项目符号或编号拆分；没有项目符号时每个非空行一项。 */
    static List<String> items(String body) {
        List<String> out = new ArrayList<>();
        if (body.isBlank()) {
            return out;
        }
        if (ITEM.matcher(body).find()) {
            for (String part : ITEM.split(body)) {
                String s = part.strip().replaceAll("\\s*\\n\\s*", " ");
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        } else {
            for (String line : body.split("\\n")) {
                if (!line.isBlank()) {
                    out.add(line.strip());
                }
            }
        }
        return out;
    }

    static List<String> citations(String s) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = CopilotService.CITE.matcher(s);
        while (m.find()) {
            out.add("S" + Integer.parseInt(m.group(1)));
        }
        return new ArrayList<>(out);
    }

    /**
     * 判断开头的可能性用语（去掉开头的标点和强调符号后，必须以词表中的用语开头；取最长的）。
     * 常见近义说法（如“非常可能”）记为标准用语；其他自造说法（如“大致可能”）不算，返回 null。
     */
    static String likelihood(String item, String language) {
        String head = item.replaceFirst("^[\\s*_\"'“”「」【\\[(（]+", "").toLowerCase(Locale.ROOT);
        List<String> terms = new ArrayList<>(LIKELIHOOD.getOrDefault(language, List.of()));
        LIKELIHOOD.values().forEach(l -> l.stream().filter(t -> !terms.contains(t)).forEach(terms::add));
        terms.addAll(SYNONYMS.keySet());
        return terms.stream().sorted(Comparator.comparingInt(String::length).reversed())
                .filter(t -> head.startsWith(t.toLowerCase(Locale.ROOT))).findFirst()
                .map(t -> SYNONYMS.getOrDefault(t, t)).orElse(null);
    }

    /** 有描述可信状态的句子，且它引用的资料不全是可信的（没有引用时看全部资料里有没有可信的）。 */
    static boolean statusClaim(String text, Set<String> trusted) {
        Matcher m = SENTENCE.matcher(text);
        while (m.find()) {
            String s = m.group();
            if (!STATUS.matcher(s).find()) {
                continue;
            }
            List<String> cites = citations(s);
            if (cites.isEmpty() ? trusted.isEmpty() : !trusted.containsAll(cites)) {
                return true;
            }
        }
        return false;
    }
}
