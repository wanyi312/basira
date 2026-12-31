package com.basira.model.capability;

import com.basira.model.config.ModelProperties;
import com.basira.model.data.DataClient;
import com.basira.model.ontology.OntologyStore;
import com.basira.model.ontology.OntologyView;
import com.basira.model.prompt.JsonOutput;
import com.basira.model.prompt.Prompt;
import com.basira.model.prompt.PromptStore;
import com.basira.model.provider.ModelCallException;
import com.basira.model.provider.ModelClient;
import com.basira.model.provider.Provider;
import com.basira.sdk.core.text.MatchKeys;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 各能力的执行（《模型引擎服务详细设计》第 2 章）。模型输出一律按结构校验（M6）：
 * 解析失败重试一次，仍失败则本次尝试失败；单条不合格（类型不在本体中、引用不存在、原文中找不到）的丢弃并计数。
 * 匹配键不由模型生成，由数据/知识服务按 SDK 的统一规则计算（2.1）。
 */
public class Capabilities {

    /** 内置能力（本服务内完成，不经过模型）。 */
    public static final Set<String> BUILTIN = Set.of("text.load", "text.extract", "transcript.load", "lang.detect", "data.store");
    /** 流水线中可以使用的能力。 */
    public static final Set<String> PIPELINE = Set.of("text.load", "text.extract", "transcript.load", "lang.detect", "asr", "translate",
            "extract.entity", "extract.relation", "embed", "summarize", "diarize", "voiceprint.extract", "ocr");
    /** 交互能力（问答、报告起草）：不进入流水线，但可以配置提供方和提示词。 */
    public static final Set<String> INTERACTIVE = Set.of("copilot", "draft", "factcheck", "brief");
    /** 可以配置提供方的能力。 */
    public static final Set<String> CONFIGURABLE;
    public static final Set<String> ALL;

    static {
        Set<String> all = new HashSet<>(PIPELINE);
        all.add("data.store");
        ALL = Set.copyOf(all);
        Set<String> conf = new HashSet<>(PIPELINE);
        conf.addAll(INTERACTIVE);
        conf.removeAll(BUILTIN);
        CONFIGURABLE = Set.copyOf(conf);
    }

    /** 文本素材上限；采集的新闻存为 JSON，含原网页（1 MB 以内）和最多 3 张配图（base64）。 */
    private static final long MAX_TEXT_BYTES = 8L * 1024 * 1024;
    /** PDF、Word 文档的大小上限（第 14 章；与上传上限一致）。 */
    private static final long MAX_DOC_BYTES = 100L * 1024 * 1024;
    private static final long MAX_AUDIO_BYTES = 200L * 1024 * 1024;
    private static final int CHUNK_CHARS = 6000;
    /**
     * 关系抽取每段的字数：比其他步骤小。实体多的长文一段 6000 字时，模型要列出的关系太多，
     * 单次调用会超过超时（2026-12-28 一篇 18k 字符的英文新闻 3 次都超时）。
     */
    public static final int RELATION_CHUNK_CHARS = 3000;
    private static final int EMBED_BATCH = 64;
    private static final Set<String> TEXT_MIME = Set.of("text/plain", "text/markdown", "text/csv", "text/html",
            "application/json", "application/xhtml+xml");

    private final DataClient data;
    private final ModelClient models;
    private final PromptStore prompts;
    private final OntologyStore ontology;
    private final ObjectMapper json;
    private final ModelProperties props;

    public Capabilities(DataClient data, ModelClient models, PromptStore prompts, OntologyStore ontology, ObjectMapper json,
                        ModelProperties props) {
        this.data = data;
        this.models = models;
        this.prompts = prompts;
        this.ontology = ontology;
        this.json = json;
        this.props = props;
    }

    /** 超时（3.4）：max(基础超时, 音频时长 × 实时率 × 2) + 排队等待上限。调用方不能缩短。 */
    public Duration timeout(Provider p, Long audioMs) {
        long ms = p.timeoutBaseMs();
        if (audioMs != null && p.rtf() != null) {
            ms = Math.max(ms, (long) (audioMs * p.rtf() * 2));
        }
        return Duration.ofMillis(ms).plus(props.getScheduler().getQueueAllowance());
    }

    public StepResult run(String capability, Provider p, StepContext ctx) {
        Duration timeout = timeout(p, ctx.durationMs());
        return switch (capability) {
            case "text.load", "text.extract" -> load(ctx, capability);
            case "transcript.load" -> transcript(ctx);
            case "lang.detect" -> detect(ctx);
            case "asr" -> asr(p, ctx, timeout);
            case "translate" -> translate(p, ctx, timeout);
            case "extract.entity" -> entities(p, ctx, timeout);
            case "extract.relation" -> relations(p, ctx, timeout);
            case "embed" -> embed(p, ctx, timeout);
            case "summarize" -> summarizeStep(p, ctx, timeout);
            case "diarize" -> diarize(p, ctx, timeout);
            case "ocr" -> ocr(p, ctx, timeout);
            case "voiceprint.extract" -> voiceprint(p, ctx, timeout);
            case "data.store" -> store(ctx);
            default -> throw new ModelCallException("UNKNOWN_CAPABILITY", capability, false, false);
        };
    }

    // ---------- 内置 ----------

    /**
     * 人工修订后的音频转写（数据服务的有效修订；没有修订时为当前结果）：代替语音转写，之后重新翻译、抽取。
     * 时间、说话人沿用修订中的；说话人的说话时长和声音相似的候选沿用当前结果（说话人身份确认按标签保留）。
     */
    private StepResult transcript(StepContext ctx) {
        List<Map<String, Object>> source;
        Integer version = null;
        try {
            java.util.Optional<Map<String, Object>> rev = data.transcript(ctx.orgId(), ctx.assetId());
            if (rev.isPresent()) {
                version = intOf(rev.get().get("version"));
                source = new ArrayList<>();
                for (Object o : (List<?>) rev.get().getOrDefault("segments", List.of())) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> m = (Map<String, Object>) o;
                    source.add(m);
                }
            } else {
                source = data.segments(ctx.orgId(), ctx.assetId());
            }
        } catch (DataClient.NotFound e) {
            throw new ModelCallException("ASSET_GONE", "asset is no longer available", false, false);
        }
        List<Map<String, Object>> segments = new ArrayList<>();
        Map<String, Integer> chars = new LinkedHashMap<>();
        for (Map<String, Object> s : source) {
            if (!(s.get("text") instanceof String t) || t.isBlank()) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", intOf(s.get("seq")));
            m.put("start_ms", s.get("start_ms"));
            m.put("end_ms", s.get("end_ms"));
            m.put("speaker_label", s.get("speaker_label"));
            m.put("text", t);
            if (s.get("language") instanceof String l) {
                m.put("language", l);
                chars.merge(l, t.length(), Integer::sum);
            }
            segments.add(m);
        }
        if (segments.isEmpty()) {
            throw new ModelCallException("NO_TEXT", "transcript is empty", false, false);
        }
        List<Map<String, Object>> speakers = new ArrayList<>();
        for (Map<String, Object> sp : data.speakers(ctx.orgId(), ctx.assetId())) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("speaker", sp.get("label"));
            m.put("total_ms", sp.get("total_ms"));
            m.put("candidates", sp.get("candidates") == null ? List.of() : sp.get("candidates"));
            speakers.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("segments", segments);
        out.put("speakers", speakers);
        chars.entrySet().stream().max(Map.Entry.comparingByValue()).ifPresent(e -> out.put("language", e.getKey()));
        if (version != null) {
            out.put("revision", version);
        }
        return StepResult.of(out, 0, Map.of("segments", segments.size()), null);
    }

    private StepResult load(StepContext ctx, String capability) {
        String mime = ctx.mimeType() == null ? "text/plain" : ctx.mimeType().toLowerCase(Locale.ROOT).split(";")[0].strip();
        if ("text.extract".equals(capability) && com.basira.sdk.doc.TextExtract.supports(mime)) {
            return document(ctx, mime);
        }
        if ("text.extract".equals(capability) && IMAGE_MIME.contains(mime)) {
            // 图片没有文本层：整张交给文字识别（流水线中的 ocr 步骤）
            return StepResult.of(Map.of("segments", List.of(), "ocr_pages", List.of(1), "image", true), 0, Map.of(), null);
        }
        if ("text.extract".equals(capability) && !TEXT_MIME.contains(mime)) {
            // 旧的 .doc、扫描图片等（OCR 不在第一期范围）
            throw new ModelCallException("UNSUPPORTED_FORMAT", "cannot extract text from " + mime, false, false);
        }
        String text = new String(content(ctx, MAX_TEXT_BYTES), StandardCharsets.UTF_8);
        if (text.startsWith("﻿")) {
            text = text.substring(1);
        }
        if (mime.contains("html")) {
            text = Texts.stripHtml(text);
        } else if ("application/json".equals(mime)) {
            // 采集的新闻、帖子等文本素材存为 {title, body, captured_at, raw}：只取标题和正文，不把元数据交给模型
            String record = Texts.textRecord(text, json);
            if (record != null) {
                List<Map<String, Object>> segments = Texts.segment(record);
                // 采集时随记录保存的新闻配图：交给文字识别（流水线中的 ocr 步骤），结果接在正文之后
                List<Map<String, Object>> images = new ArrayList<>();
                try {
                    int n = json.readTree(text).path("raw").path("article").path("images").size();
                    for (int i = 0; i < n; i++) {
                        images.add(Map.of("ref", "news:" + i, "before_seq", segments.size()));
                    }
                } catch (java.io.IOException e) {
                    // 已能解析出标题和正文，不会走到这里
                }
                return StepResult.of(images.isEmpty() ? Map.of("segments", segments)
                        : Map.of("segments", segments, "ocr_images", images), 0, Map.of(), null);
            }
        }
        return StepResult.of(Map.of("segments", Texts.segment(text)), 0, Map.of(), null);
    }

    /** PDF（按页，段落带页码）、Word（按段落）。没有文本层的扫描件报 NO_TEXT。 */
    private StepResult document(StepContext ctx, String mime) {
        com.basira.sdk.doc.TextExtract.Result r;
        try {
            r = com.basira.sdk.doc.TextExtract.extract(mime, content(ctx, MAX_DOC_BYTES));
        } catch (com.basira.sdk.doc.TextExtract.Failure e) {
            throw new ModelCallException(switch (e.kind()) {
                case ENCRYPTED -> "ENCRYPTED_DOCUMENT";
                case TOO_LARGE -> "CONTENT_TOO_LARGE";
                case UNSUPPORTED -> "UNSUPPORTED_FORMAT";
                case CORRUPT -> "CORRUPT_DOCUMENT";
            }, e.getMessage(), false, false);
        }
        List<Integer> partEnds = new ArrayList<>();
        List<Map<String, Object>> segments = documentSegments(r, partEnds);
        // 扫描件（或其中个别页）没有文本层：这些页交给文字识别（流水线中的 ocr 步骤）；
        // 有文字的页中的图表、截图和 Word 插入的图片也交给文字识别，结果插在原来的位置
        List<Integer> scanned = r.pagesWithoutText();
        List<Map<String, Object>> images = new ArrayList<>();
        for (com.basira.sdk.doc.TextExtract.EmbeddedImage i : r.images()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ref", i.ref());
            m.put("page", i.page());
            m.put("before_seq", i.afterPart() == 0 ? 0 : partEnds.get(i.afterPart() - 1));
            images.add(m);
        }
        if (segments.isEmpty() && scanned.isEmpty() && images.isEmpty()) {
            throw new ModelCallException("NO_TEXT", "document has no text layer", false, false);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("segments", segments);
        out.put("pages", r.pages());
        out.put("truncated", r.truncated());
        if (!scanned.isEmpty()) {
            out.put("ocr_pages", scanned);
        }
        if (!images.isEmpty()) {
            out.put("ocr_images", images);
        }
        return StepResult.of(out, 0, Map.of(), null);
    }

    /** 每页（或段落）各自切分，序号连续；PDF 的段带页码。 */
    static List<Map<String, Object>> documentSegments(com.basira.sdk.doc.TextExtract.Result r) {
        return documentSegments(r, new ArrayList<>());
    }

    /**
     * 同上；{@code partEnds} 收到每个片段之后的段落总数（第 i 个片段的段落是 {@code [partEnds[i-1], partEnds[i])}），
     * 用于把内嵌图片的识别结果插在图片所在的段落之后。
     */
    static List<Map<String, Object>> documentSegments(com.basira.sdk.doc.TextExtract.Result r, List<Integer> partEnds) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (com.basira.sdk.doc.TextExtract.Part p : r.parts()) {
            for (Map<String, Object> s : Texts.segment(p.text())) {
                Map<String, Object> m = new LinkedHashMap<>(s);
                m.put("seq", out.size());
                if (p.page() != null) {
                    m.put("page", p.page());
                }
                out.add(m);
            }
            partEnds.add(out.size());
        }
        return out;
    }

    private byte[] content(StepContext ctx, long max) {
        try {
            return data.content(ctx.orgId(), ctx.assetId(), max);
        } catch (DataClient.NotFound e) {
            throw new ModelCallException("ASSET_GONE", "asset is no longer available", false, false);
        }
    }

    private StepResult detect(StepContext ctx) {
        if (ctx.segments().isEmpty() && (!ctx.list("text.extract", "ocr_pages").isEmpty()
                || !ctx.list("text.extract", "ocr_images").isEmpty())) {
            // 扫描件、图片：没有配置文字识别提供方（ocr 步骤以 NO_PROVIDER 跳过）报 NO_TEXT；
            // 识别失败（没有输出）、被拒绝或长时间繁忙而跳过报 OCR_FAILED（可以稍后重新处理）
            if (!"NO_PROVIDER".equals(ctx.output("ocr").get("skipped"))) {
                throw new ModelCallException("OCR_FAILED", "text recognition failed", false, false);
            }
            throw new ModelCallException("NO_TEXT", "document has no text layer and no OCR result", false, false);
        }
        StringBuilder all = new StringBuilder();
        List<Map<String, Object>> perSegment = new ArrayList<>();
        for (Map<String, Object> s : ctx.segments()) {
            String t = String.valueOf(s.get("text"));
            all.append(t, 0, Math.min(t.length(), 2000)).append('\n');
            String l = Texts.detectScript(t);
            if (l != null) {
                perSegment.add(Map.of("seq", s.get("seq"), "language", l));
            }
        }
        // 声明语种优先（评审 Z45）：文字判断只能区分文字体系（法语和英语、乌克兰语和俄语都分不出），不能改写同一体系内的声明。
        // 声明与实际文字体系不符（例如声明俄语、正文是阿拉伯字母）时以识别为准，并标记冲突，提示核对素材语种
        String declared = Texts.normalizeLang(ctx.language());
        String detected = Texts.detectScript(all.toString());
        String lang;
        Map<String, Object> out = new LinkedHashMap<>();
        if (declared == null) {
            lang = detected;
        } else if (detected == null || Texts.sameScript(declared, detected)) {
            lang = declared;
        } else {
            lang = detected;
            out.put("conflict", Map.of("declared", declared, "detected", detected));
        }
        if (declared != null && lang != null) {
            // 段落标签也服从声明：同一文字体系内的段落用声明语种
            String fl = lang;
            perSegment.replaceAll(m -> Texts.sameScript(fl, String.valueOf(m.get("language")))
                    ? Map.of("seq", m.get("seq"), "language", fl) : m);
        }
        out.put("language", lang);
        out.put("segments", perSegment);
        return StepResult.of(out, 0, Map.of(), null);
    }

    // ---------- 文字识别（OCR） ----------

    static final Set<String> IMAGE_MIME = Set.of("image/jpeg", "image/png", "image/tiff");
    /** 一份文档最多识别的页数（超过的页不识别，记入 ocr_truncated）。 */
    static final int MAX_OCR_PAGES = 100;

    /** 内嵌图片、新闻配图：版面块置信度低于此值的丢弃，整张图识别出的有效字符少于此数的丢弃（水印、台标、logo）。 */
    static final double MIN_IMAGE_BLOCK_CONFIDENCE = 0.6;
    static final int MIN_IMAGE_CHARS = 10;

    /**
     * 文字识别。三种来源，识别结果与已有的文字按位置合并成新的段落列表（之后的步骤用这份结果）：
     * <ul>
     *   <li>扫描页（PDF 中没有文字层的页）、上传的图片：整页识别，段落 {@code origin=ocr}；识别失败则本步骤失败；</li>
     *   <li>有文字的 PDF 页中的图表截图、Word 插入的图片（文本提取的 {@code ocr_images}），新闻配图（文本读取的
     *       {@code ocr_images}）：识别结果插在图片所在位置之后，段落 {@code origin=ocr_image}；过滤噪声（见上），
     *       单张图片识别失败只跳过并计数（正文已有文字，不因配图失败而失败）。</li>
     * </ul>
     * 没有需要识别的内容时什么也不做。
     */
    private StepResult ocr(Provider p, StepContext ctx, Duration timeout) {
        String from = ctx.outputs().containsKey("text.extract") ? "text.extract" : "text.load";
        List<Integer> pages = new ArrayList<>();
        for (Object o : ctx.list(from, "ocr_pages")) {
            Integer n = intOf(o);
            if (n != null && n > 0) {
                pages.add(n);
            }
        }
        List<Map<String, Object>> wanted = ctx.list(from, "ocr_images");
        if (pages.isEmpty() && wanted.isEmpty()) {
            return StepResult.of(Map.of("skipped", "HAS_TEXT"), 0, Map.of(), null);
        }
        boolean truncated = pages.size() > MAX_OCR_PAGES;
        List<Integer> todo = truncated ? pages.subList(0, MAX_OCR_PAGES) : pages;
        boolean image = Boolean.TRUE.equals(ctx.output(from).get("image"));
        String mime = ctx.mimeType() == null ? "" : ctx.mimeType().toLowerCase(Locale.ROOT).split(";")[0].strip();
        byte[] content = content(ctx, "application/json".equals(mime) ? MAX_TEXT_BYTES : MAX_DOC_BYTES);
        List<com.basira.sdk.doc.OcrImages.Image> pageImages;
        List<com.basira.sdk.doc.OcrImages.Embedded> embedded;
        try {
            pageImages = todo.isEmpty() ? List.of() : image ? List.of(com.basira.sdk.doc.OcrImages.picture(content))
                    : com.basira.sdk.doc.OcrImages.pdfPages(content, todo);
            List<String> refs = wanted.stream().map(m -> String.valueOf(m.get("ref"))).toList();
            embedded = "application/json".equals(mime) ? newsImages(content, refs)
                    : com.basira.sdk.doc.OcrImages.embedded(mime, content, refs);
        } catch (com.basira.sdk.doc.TextExtract.Failure e) {
            throw new ModelCallException(switch (e.kind()) {
                case ENCRYPTED -> "ENCRYPTED_DOCUMENT";
                case TOO_LARGE -> "CONTENT_TOO_LARGE";
                case UNSUPPORTED -> "UNSUPPORTED_FORMAT";
                case CORRUPT -> "CORRUPT_DOCUMENT";
            }, e.getMessage(), false, false);
        }
        int[] stat = new int[4]; // 块数、字符数、丢弃的图片、失败的图片
        // 排序键：页码（没有页码为 0）、页内位置（原有段落 2i+1，插在第 i 段之前的图片 2i，扫描页 0）
        List<Object[]> entries = new ArrayList<>();
        List<Map<String, Object>> base = ctx.list(from, "segments");
        for (int i = 0; i < base.size(); i++) {
            Map<String, Object> m = new LinkedHashMap<>(base.get(i));
            m.put("origin", "text");
            Integer page = intOf(m.get("page"));
            entries.add(new Object[] {page == null ? 0 : page, 2L * i + 1, List.of(m)});
        }
        for (com.basira.sdk.doc.OcrImages.Image img : pageImages) {
            List<ModelClient.OcrBlock> found = models.ocr(p, img.jpeg(), ctx.assetId() + "-p" + img.page() + ".jpg", timeout);
            List<Map<String, Object>> segs = recognized(found, false, stat, "ocr");
            if (!image) {
                segs.forEach(m -> m.put("page", img.page()));
            }
            entries.add(new Object[] {image ? 0 : img.page(), 0L, segs});
        }
        Map<String, Map<String, Object>> where = new LinkedHashMap<>();
        wanted.forEach(m -> where.put(String.valueOf(m.get("ref")), m));
        // 正文里已有的行、前面图片里已出现的行不再重复（台标、水印、同一画面的多帧截图）
        Set<String> seen = new HashSet<>();
        for (Map<String, Object> m : base) {
            for (String line : String.valueOf(m.get("text")).split("\n")) {
                String k = lineKey(line);
                if (!k.isEmpty()) {
                    seen.add(k);
                }
            }
        }
        int imagesDone = 0;
        RuntimeException lastFailure = null;
        for (com.basira.sdk.doc.OcrImages.Embedded e : embedded) {
            Map<String, Object> at = where.get(e.ref());
            List<ModelClient.OcrBlock> found;
            try {
                found = models.ocr(p, e.image().jpeg(), ctx.assetId() + "-img" + imagesDone + ".jpg", timeout);
            } catch (RuntimeException ex) {
                stat[3]++;
                lastFailure = ex;
                continue;
            }
            imagesDone++;
            List<Map<String, Object>> segs = recognized(found, true, stat, "ocr_image", seen);
            if (segs.isEmpty()) {
                stat[2]++;
                continue;
            }
            Integer page = intOf(at.get("page"));
            if (page != null) {
                segs.forEach(m -> m.put("page", page));
            }
            Integer before = intOf(at.get("before_seq"));
            entries.add(new Object[] {page == null ? 0 : page, 2L * (before == null ? base.size() : before), segs});
        }
        // 一张都没识别成功（提供方不可用等）：本步骤失败，按可选步骤跳过或重试，不当作“图片中没有文字”
        if (lastFailure != null && imagesDone == 0 && pageImages.isEmpty()) {
            throw lastFailure;
        }
        entries.sort(java.util.Comparator.<Object[]>comparingInt(x -> (Integer) x[0]).thenComparingLong(x -> (Long) x[1]));
        List<Map<String, Object>> merged = new ArrayList<>();
        for (Object[] x : entries) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> segs = (List<Map<String, Object>>) x[2];
            for (Map<String, Object> s : segs) {
                Map<String, Object> m = new LinkedHashMap<>(s);
                m.put("seq", merged.size());
                merged.add(m);
            }
        }
        if (merged.isEmpty()) {
            throw new ModelCallException("NO_TEXT", "no text found by OCR", false, false);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("segments", merged);
        out.put("ocr_pages", pageImages.stream().map(com.basira.sdk.doc.OcrImages.Image::page).toList());
        out.put("ocr_truncated", truncated);
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("pages", pageImages.size());
        metrics.put("images", imagesDone);
        metrics.put("images_dropped", stat[2]);
        metrics.put("images_failed", stat[3]);
        metrics.put("blocks", stat[0]);
        metrics.put("chars", stat[1]);
        return StepResult.of(out, pageImages.size() + imagesDone, metrics, null);
    }

    /** 一张图片的识别结果切成段落：块内折行连起来，块之间空行分隔；段落带平均置信度。图片中的文字过滤噪声。 */
    public static List<Map<String, Object>> recognized(List<ModelClient.OcrBlock> found, boolean picture, int[] stat, String origin) {
        return recognized(found, picture, stat, origin, null);
    }

    /**
     * 同上。图片中的文字（{@code picture}）：整张图的文字合成一段（块之间换行，不再按块切成一两个词的碎片，翻译时有上下文）；
     * {@code seen} 不为空时，去掉正文或前面的图片里已经出现过的行（台标、水印、同一画面的重复帧），并把本图的行记入。
     */
    public static List<Map<String, Object>> recognized(List<ModelClient.OcrBlock> found, boolean picture, int[] stat, String origin,
                                                       Set<String> seen) {
        StringBuilder text = new StringBuilder();
        double conf = 0;
        int confN = 0;
        int useful = 0;
        for (ModelClient.OcrBlock b : found) {
            if (picture && b.confidence() != null && b.confidence() < MIN_IMAGE_BLOCK_CONFIDENCE) {
                continue;
            }
            String t = com.basira.sdk.doc.TextExtract.joinLines(b.lines());
            if (picture && seen != null) {
                t = unseenLines(t, seen);
            }
            if (t.isBlank()) {
                continue;
            }
            text.append(text.isEmpty() ? "" : picture ? "\n" : "\n\n").append(t);
            useful += (int) t.codePoints().filter(Character::isLetterOrDigit).count();
            if (b.confidence() != null) {
                conf += b.confidence();
                confN++;
            }
            stat[0]++;
        }
        if (picture && useful < MIN_IMAGE_CHARS) {
            return new ArrayList<>();
        }
        stat[1] += text.length();
        List<Map<String, Object>> segs = new ArrayList<>();
        for (Map<String, Object> s : Texts.segment(text.toString())) {
            Map<String, Object> m = new LinkedHashMap<>(s);
            if (confN > 0) {
                m.put("confidence", Math.round(conf / confN * 1000) / 1000.0);
            }
            m.put("origin", origin);
            segs.add(m);
        }
        return segs;
    }

    /** 行的比较键：只留字母和数字，小写（“FRANCE 24”与“France24”视为同一行）。 */
    public static String lineKey(String line) {
        StringBuilder k = new StringBuilder();
        line.codePoints().filter(Character::isLetterOrDigit).forEach(c -> k.appendCodePoint(Character.toLowerCase(c)));
        return k.toString();
    }

    /** 去掉已出现过的行，并把留下的行记入 {@code seen}。 */
    public static String unseenLines(String text, Set<String> seen) {
        StringBuilder out = new StringBuilder();
        for (String line : text.split("\n")) {
            String k = lineKey(line);
            if (k.isEmpty() || !seen.add(k)) {
                continue;
            }
            out.append(out.isEmpty() ? "" : "\n").append(line.strip());
        }
        return out.toString();
    }

    /** 新闻配图：采集时随原始记录保存（{@code raw.article.images[i].data}，base64），引用为 {@code news:i}。 */
    private List<com.basira.sdk.doc.OcrImages.Embedded> newsImages(byte[] content, List<String> refs) {
        List<com.basira.sdk.doc.OcrImages.Embedded> out = new ArrayList<>();
        com.fasterxml.jackson.databind.JsonNode imgs;
        try {
            imgs = json.readTree(content).path("raw").path("article").path("images");
        } catch (java.io.IOException e) {
            return out;
        }
        for (String ref : refs) {
            if (!ref.startsWith("news:")) {
                continue;
            }
            try {
                int i = Integer.parseInt(ref.substring(5));
                byte[] b = java.util.Base64.getDecoder().decode(imgs.path(i).path("data").asText(""));
                com.basira.sdk.doc.OcrImages.Image img = com.basira.sdk.doc.OcrImages.picture(b);
                if (img.width() >= 200 && img.height() >= 100) {
                    out.add(new com.basira.sdk.doc.OcrImages.Embedded(ref, img));
                }
            } catch (RuntimeException e) {
                // 解不开或太小：跳过
            }
        }
        return out;
    }

    // ---------- 语音转写 ----------

    private StepResult asr(Provider p, StepContext ctx, Duration timeout) {
        byte[] audio = content(ctx, MAX_AUDIO_BYTES);
        ModelClient.Transcript t = models.transcribe(p, audio, ctx.assetId() + extension(ctx.mimeType()),
                Texts.normalizeLang(ctx.language()), timeout);
        List<Map<String, Object>> segments = new ArrayList<>();
        for (Map<String, Object> s : t.segments()) {
            if (s.get("text") instanceof String text && !text.isBlank()) {
                Map<String, Object> m = new LinkedHashMap<>(s);
                m.put("seq", segments.size());
                segments.add(m);
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("language", Texts.normalizeLang(t.language()));
        out.put("segments", segments);
        long seconds = (long) Math.ceil(t.durationSeconds() > 0 ? t.durationSeconds()
                : (ctx.durationMs() == null ? 0 : ctx.durationMs() / 1000.0));
        return StepResult.of(out, seconds, Map.of(), null);
    }

    private com.basira.model.voiceprint.VoiceprintService voiceprints;

    public void setVoiceprints(com.basira.model.voiceprint.VoiceprintService voiceprints) {
        this.voiceprints = voiceprints;
    }

    /** 说话人分离：输出按时间排列的说话人分段 {@code turns: [{speaker, start_ms, end_ms}]}。 */
    private StepResult diarize(Provider p, StepContext ctx, Duration timeout) {
        byte[] audio = content(ctx, MAX_AUDIO_BYTES);
        List<ModelClient.Turn> turns = models.diarize(p, audio, ctx.assetId() + extension(ctx.mimeType()), timeout);
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> speakers = new java.util.TreeSet<>();
        long last = 0;
        for (ModelClient.Turn t : turns) {
            out.add(Map.of("speaker", t.speaker(), "start_ms", t.startMs(), "end_ms", t.endMs()));
            speakers.add(t.speaker());
            last = Math.max(last, t.endMs());
        }
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("speakers", new ArrayList<>(speakers));
        o.put("turns", out);
        long seconds = (long) Math.ceil((ctx.durationMs() != null ? ctx.durationMs() : last) / 1000.0);
        return StepResult.of(o, seconds, Map.of("speakers", speakers.size()), null);
    }

    /**
     * 声纹：对说话人分离得到的每个说话人提取声纹，在本组织声纹库中比对（同一引擎），输出候选（“声音相似，待确认”）。
     * 说话时长不足 {@code model.voiceprint.min-search-ms} 的说话人不提取。向量本身不进入作业结果。
     */
    @SuppressWarnings("unchecked")
    private StepResult voiceprint(Provider p, StepContext ctx, Duration timeout) {
        if ("PUBLIC".equals(ctx.orgId())) {
            return StepResult.skip("public data is not matched"); // 不建立公共声纹库（第 6 章）
        }
        List<Map<String, Object>> turns = ctx.list("diarize", "turns");
        if (turns.isEmpty()) {
            return StepResult.skip("no speakers");
        }
        long minMs = voiceprints == null ? 3000 : voiceprints.settings().minSearchMs();
        Map<String, Long> spoken = new LinkedHashMap<>();
        List<ModelClient.Turn> list = new ArrayList<>();
        for (Map<String, Object> t : turns) {
            String sp = (String) t.get("speaker");
            long s = ((Number) t.get("start_ms")).longValue();
            long e = ((Number) t.get("end_ms")).longValue();
            spoken.merge(sp, e - s, Long::sum);
            list.add(new ModelClient.Turn(sp, s, e));
        }
        Set<String> enough = new java.util.HashSet<>();
        spoken.forEach((k, v) -> {
            if (v >= minMs) {
                enough.add(k);
            }
        });
        if (enough.isEmpty()) {
            return StepResult.skip("speakers too short");
        }
        byte[] audio = content(ctx, MAX_AUDIO_BYTES);
        List<ModelClient.Voiceprint> vps = models.voiceprints(p, audio, ctx.assetId() + extension(ctx.mimeType()),
                list.stream().filter(t -> enough.contains(t.speaker())).toList(), timeout);
        String engine = com.basira.model.voiceprint.VoiceprintService.engine(p);
        List<Map<String, Object>> speakers = new ArrayList<>();
        for (ModelClient.Voiceprint v : vps) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("speaker", v.speaker());
            m.put("duration_ms", spoken.getOrDefault(v.speaker(), v.durationMs()));
            m.put("candidates", voiceprints == null ? List.of() : voiceprints.search(ctx.orgId(), engine, v.vector()));
            speakers.add(m);
        }
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("engine", engine);
        o.put("searched", voiceprints != null && voiceprints.enabled() && !"PUBLIC".equals(ctx.orgId()));
        o.put("speakers", speakers);
        long seconds = enough.stream().mapToLong(spoken::get).sum() / 1000;
        return StepResult.of(o, seconds, Map.of("speakers", speakers.size()), null);
    }

    /** 转写段和说话人分段按时间重叠最多的说话人对齐。 */
    static String speakerOf(Map<String, Object> seg, List<Map<String, Object>> turns) {
        if (!(seg.get("start_ms") instanceof Number a) || !(seg.get("end_ms") instanceof Number b)) {
            return null;
        }
        Map<String, Long> overlap = new HashMap<>();
        for (Map<String, Object> t : turns) {
            long o = Math.min(b.longValue(), ((Number) t.get("end_ms")).longValue())
                    - Math.max(a.longValue(), ((Number) t.get("start_ms")).longValue());
            if (o > 0) {
                overlap.merge((String) t.get("speaker"), o, Long::sum);
            }
        }
        return overlap.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
    }

    private static String extension(String mime) {
        if (mime == null) {
            return ".bin";
        }
        return switch (mime.toLowerCase(Locale.ROOT)) {
            case "audio/mpeg", "audio/mp3" -> ".mp3";
            case "audio/wav", "audio/x-wav", "audio/wave" -> ".wav";
            case "audio/ogg" -> ".ogg";
            case "audio/flac" -> ".flac";
            case "audio/mp4", "audio/m4a", "audio/x-m4a" -> ".m4a";
            case "audio/webm" -> ".webm";
            default -> ".bin";
        };
    }

    // ---------- 翻译 ----------

    /**
     * 翻译成多种目标语言（参数 target 为单个、targets 为列表，默认 {@code model.translate-targets}），与原文语种相同的跳过。
     * 输出 {@code translations}：语言 → [{seq, text}]；{@code target}、{@code segments} 为第一个目标语言（主译文，兼容旧格式）。
     */
    private StepResult translate(Provider p, StepContext ctx, Duration timeout) {
        List<String> wanted;
        if (ctx.params().get("target") instanceof String t) {
            wanted = List.of(t);
        } else if (ctx.params().get("targets") instanceof List<?> l && !l.isEmpty()) {
            wanted = l.stream().map(String::valueOf).toList();
        } else {
            wanted = props.getTranslateTargets();
        }
        String source = ctx.detectedLanguage();
        List<String> targets = wanted.stream().map(Texts::normalizeLang).filter(java.util.Objects::nonNull).distinct()
                .filter(t -> !t.equals(source)).toList();
        List<Map<String, Object>> segments = ctx.segments();
        if (segments.isEmpty()) {
            return StepResult.skip("empty");
        }
        if (targets.isEmpty()) {
            return StepResult.skip("same_language");
        }
        Prompt prompt = prompts.resolve("translate", p.modelFamily());
        Map<String, Object> translations = new LinkedHashMap<>();
        long units = 0;
        int dropped = 0;
        // 图片中的文字单独翻译，源语言交给模型判断：配图里常有别的语言（如英文新闻配图中的塞尔维亚语街牌），
        // 按全文语种翻译时模型会原样返回。配图文字翻译失败不影响正文
        List<Map<String, Object>> body = segments.stream().filter(m -> !"ocr_image".equals(m.get("origin"))).toList();
        List<Map<String, Object>> pictures = segments.stream().filter(m -> "ocr_image".equals(m.get("origin"))).toList();
        int pictureFailures = 0;
        for (String target : targets) {
            long[] counters = new long[2];
            List<Map<String, Object>> out = new ArrayList<>();
            if (!body.isEmpty()) {
                out.addAll(translateTo(p, prompt, body, target, source, timeout, counters));
            }
            if (!pictures.isEmpty()) {
                try {
                    out.addAll(translateTo(p, prompt, pictures, target, null, timeout, counters));
                } catch (ModelCallException e) {
                    pictureFailures++;
                }
            }
            out.sort(java.util.Comparator.comparingInt(m -> ((Number) m.get("seq")).intValue()));
            translations.put(target, out);
            units += counters[0];
            dropped += (int) counters[1];
        }
        return StepResult.of(Map.of("target", targets.get(0), "segments", translations.get(targets.get(0)),
                "targets", targets, "translations", translations), units,
                Map.of("dropped", dropped, "picture_failures", pictureFailures), prompt.version());
    }

    /** 语言代码 → 提示词中的语言名（代码不在表中时原样使用）。 */
    private static final Map<String, String> TARGET_NAMES = Map.of("zh", "Simplified Chinese (zh)", "en", "English (en)",
            "ar", "Modern Standard Arabic (ar)", "ru", "Russian (ru)", "fr", "French (fr)", "es", "Spanish (es)");

    /** 提示词中的目标语言写完整名称：只给代码（如 ar）时模型常常仍用英文输出。 */
    static String languageName(String code) {
        return TARGET_NAMES.getOrDefault(code, code);
    }

    /** 翻译成一种语言；counters[0] 累加计量单位，counters[1] 累加丢弃条数。 */
    private List<Map<String, Object>> translateTo(Provider p, Prompt prompt, List<Map<String, Object>> segments, String target,
                                                  String source, Duration timeout, long[] counters) {
        Map<String, String> vars = Map.of("target_language", languageName(target),
                "source_language", source == null ? "auto" : source);
        Map<Integer, String> result = new LinkedHashMap<>();
        long units = 0;
        int dropped = 0;
        for (List<Map<String, Object>> chunk : chunks(segments)) {
            Set<Integer> expected = seqs(chunk);
            ModelClient.Chat[] holder = new ModelClient.Chat[1];
            Map<String, Object> o = chatJson(p, prompt, vars, numbered(chunk), timeout, holder);
            units += holder[0].tokens();
            int got = 0;
            for (Map<String, Object> item : items(o, "segments")) {
                Integer seq = intOf(item.get("seq"));
                if (seq != null && expected.contains(seq) && item.get("text") instanceof String tx && !tx.isBlank()) {
                    result.put(seq, tx.strip());
                    got++;
                } else {
                    dropped++;
                }
            }
            if (got * 2 < expected.size()) {
                throw ModelCallException.invalidOutput("translation is missing most segments");
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        result.forEach((seq, tx) -> out.add(Map.of("seq", seq, "text", tx)));
        counters[0] += units;
        counters[1] += dropped;
        return out;
    }

    // ---------- 实体抽取 ----------

    private StepResult entities(Provider p, StepContext ctx, Duration timeout) {
        OntologyView onto = ontology.version(ctx.ontologyVersion());
        List<Map<String, Object>> segments = ctx.segments();
        if (segments.isEmpty() || onto.entityCodes().isEmpty()) {
            return StepResult.of(Map.of("mentions", List.of()), 0, Map.of(), null);
        }
        Map<Integer, String> bySeq = texts(segments);
        Prompt prompt = prompts.resolve("extract.entity", p.modelFamily());
        Map<String, String> vars = Map.of("entity_types", onto.describeEntities());
        List<Map<String, Object>> mentions = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<Integer, Integer> cursor = new HashMap<>();
        long units = 0;
        int dropped = 0;
        int seqFixed = 0;
        int emptyRetries = 0;
        int tailRetries = 0;
        int emptyAfterRetry = 0;
        for (List<Map<String, Object>> chunk : chunks(segments)) {
            int[] stat = new int[3]; // [0] 采用的提及数，[1] 丢弃数，[2] 改正了段序号的提及数
            int before = mentions.size();
            units += entityChunk(p, prompt, vars, chunk, timeout, onto, bySeq, seen, cursor, mentions, stat);
            // 模型常在列表中途收尾：末尾几段一个提及都没有（整块为空是特例）。这几段有一定文字量时，只把这几段再请求一次（每块只重试一次）。
            // 已采用的提及保留，重试的结果按同样的规则校验、去重后追加
            List<Map<String, Object>> tail = uncoveredTail(chunk, mentions.subList(before, mentions.size()));
            if (!tail.isEmpty() && letters(tail) >= EMPTY_RETRY_LETTERS) {
                if (tail.size() == chunk.size()) {
                    emptyRetries++;
                } else {
                    tailRetries++;
                }
                int[] retry = new int[3];
                units += entityChunk(p, prompt, vars, tail, timeout, onto, bySeq, seen, cursor, mentions, retry);
                if (retry[0] == 0) {
                    emptyAfterRetry++;
                }
                stat[1] += retry[1];
                stat[2] += retry[2];
            }
            dropped += stat[1];
            seqFixed += stat[2];
        }
        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("dropped", dropped);
        if (seqFixed > 0) {
            metrics.put("seq_fixed", seqFixed);
        }
        if (emptyRetries > 0) {
            metrics.put("empty_retries", emptyRetries);
        }
        if (tailRetries > 0) {
            metrics.put("tail_retries", tailRetries);
        }
        if (emptyRetries + tailRetries > 0) {
            metrics.put("empty_after_retry", emptyAfterRetry);
        }
        return StepResult.of(Map.of("mentions", mentions), units, metrics, prompt.version());
    }

    /** 一块文字里至少有这么多字母（各种文字都算）时，抽取结果为空才重试。标题、短讯没有实体很正常，不重试。 */
    static final int EMPTY_RETRY_LETTERS = 100;

    /** 块中最后一个有提及的段之后的各段（一个提及都没有时为整块）。 */
    static List<Map<String, Object>> uncoveredTail(List<Map<String, Object>> chunk, List<Map<String, Object>> found) {
        int last = -1;
        for (int i = 0; i < chunk.size(); i++) {
            Integer seq = intOf(chunk.get(i).get("seq"));
            for (Map<String, Object> m : found) {
                if (seq != null && seq.equals(intOf(m.get("segment_seq")))) {
                    last = i;
                    break;
                }
            }
        }
        return chunk.subList(last + 1, chunk.size());
    }

    static int letters(List<Map<String, Object>> chunk) {
        int n = 0;
        for (Map<String, Object> s : chunk) {
            String t = String.valueOf(s.get("text"));
            for (int i = 0; i < t.length(); ) {
                int cp = t.codePointAt(i);
                i += Character.charCount(cp);
                if (Character.isLetter(cp)) {
                    n++;
                }
            }
        }
        return n;
    }

    /** 对一块段落请求一次实体抽取，校验后把采用的提及加入 {@code mentions}。返回用量；stat[0] 采用数、stat[1] 丢弃数、stat[2] 改正段序号数。 */
    private long entityChunk(Provider p, Prompt prompt, Map<String, String> vars, List<Map<String, Object>> chunk, Duration timeout,
                             OntologyView onto, Map<Integer, String> bySeq, Set<String> seen, Map<Integer, Integer> cursor,
                             List<Map<String, Object>> mentions, int[] stat) {
        ModelClient.Chat[] holder = new ModelClient.Chat[1];
        Map<String, Object> o = chatJson(p, prompt, vars, numbered(chunk), timeout, holder);
        for (Map<String, Object> m : items(o, "mentions")) {
            Integer seq = intOf(m.get("seq"));
            String text = m.get("text") instanceof String s ? s.strip() : null;
            String type = onto.entityType(m.get("type") instanceof String s ? s : null);
            String segText = seq == null ? null : bySeq.get(seq);
            if (segText == null || text == null || text.isEmpty() || text.length() > 256 || type == null) {
                stat[1]++;
                continue;
            }
            // 位置由控制面在原文中查找，不采用模型给出的位置；原文中找不到的提及视为编造，丢弃
            int from = segText.indexOf(text, cursor.getOrDefault(seq, 0));
            if (from < 0) {
                from = segText.indexOf(text);
            }
            if (from < 0) {
                // 模型常把提及标到相邻段的序号上：在同一块的其他段里找，最近的段优先，找到就改正序号
                Integer fixed = null;
                int best = Integer.MAX_VALUE;
                for (Map<String, Object> s : chunk) {
                    Integer other = intOf(s.get("seq"));
                    String t = other == null || other.equals(seq) ? null : bySeq.get(other);
                    if (t != null && t.contains(text) && Math.abs(other - seq) < best) {
                        fixed = other;
                        best = Math.abs(other - seq);
                    }
                }
                if (fixed != null) {
                    seq = fixed;
                    segText = bySeq.get(seq);
                    from = segText.indexOf(text, cursor.getOrDefault(seq, 0));
                    if (from < 0) {
                        from = segText.indexOf(text);
                    }
                    stat[2]++;
                }
            }
            if (from < 0) {
                stat[1]++;
                continue;
            }
            if (!seen.add(seq + ":" + from + ":" + text.length() + ":" + type)) {
                continue;
            }
            cursor.put(seq, from + text.length());
            Map<String, Object> mention = new LinkedHashMap<>();
            mention.put("ref", "m" + (mentions.size() + 1));
            mention.put("segment_seq", seq);
            mention.put("text", text);
            mention.put("entity_type", type);
            mention.put("identifiers", identifiers(onto.identifiers(type).keySet(), m.get("identifiers"), chunkText(chunk)));
            List<String> aliases = aliases(m.get("aliases"), text, chunkText(chunk));
            if (!aliases.isEmpty()) {
                mention.put("aliases", aliases);
            }
            Map<String, Object> props = properties(onto.properties(type), m.get("properties"), chunkText(chunk));
            if (!props.isEmpty()) {
                mention.put("properties", props);
            }
            mention.put("char_start", from);
            mention.put("char_end", from + text.length());
            mention.put("confidence", confidence(m.get("confidence")));
            mentions.add(mention);
            stat[0]++;
        }
        return holder[0].tokens();
    }

    /**
     * 提及的属性（评审 R5-P04）：只保留本体为该类型定义的属性，枚举值须在列表中、数字须为数字、日期须为 YYYY-MM-DD，
     * 文本最长 200 字且须符合本体给的格式（pattern），最多 10 个。完整校验在数据/知识服务写入图谱时进行。
     */
    public static Map<String, Object> properties(Map<String, OntologyView.PropertyDef> defs, Object raw) {
        return properties(defs, raw, null);
    }

    /** 每个提及最多的别名数。 */
    static final int MAX_ALIASES = 3;

    /**
     * 提及的别名（doc/实体手工合并设计.md 第 9 节）：必须出自本批原文，与提及本身不同（忽略大小写和空格），2–200 字，去重，最多 3 个。
     */
    public static List<String> aliases(Object raw, String text, String source) {
        List<String> out = new ArrayList<>();
        if (!(raw instanceof List<?> l) || source == null) {
            return out;
        }
        Set<String> seen = new LinkedHashSet<>();
        seen.add(aliasKey(text));
        for (Object o : l) {
            if (out.size() >= MAX_ALIASES) {
                break;
            }
            String a = o instanceof String s ? s.strip() : null;
            if (a == null || a.length() < 2 || a.length() > 200 || !source.contains(a) || !seen.add(aliasKey(a))) {
                continue;
            }
            out.add(a);
        }
        return out;
    }

    private static String aliasKey(String s) {
        return s == null ? "" : s.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static String chunkText(List<Map<String, Object>> chunk) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> s : chunk) {
            if (s.get("text") instanceof String t) {
                sb.append(t).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * @param source 本批分段的原文：坐标文字必须出自原文（{@link Coords#fromText}）；为 null 时不接受坐标
     */
    public static Map<String, Object> properties(Map<String, OntologyView.PropertyDef> defs, Object raw, String source) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!(raw instanceof Map<?, ?> m)) {
            return out;
        }
        for (Map.Entry<?, ?> e : m.entrySet()) {
            OntologyView.PropertyDef d = e.getKey() instanceof String k ? defs.get(k) : null;
            Object v = e.getValue();
            if (out.size() >= 10 || d == null || v == null) {
                continue;
            }
            switch (d.dataType()) {
                case "NUMBER" -> {
                    if (v instanceof Number) {
                        out.put(d.code(), v);
                    }
                }
                case "ENUM" -> {
                    if (v instanceof String s && d.enumValues().contains(s.strip())) {
                        out.put(d.code(), s.strip());
                    }
                }
                case "DATE" -> {
                    if (v instanceof String s && s.strip().matches("\\d{4}-\\d{2}-\\d{2}")) {
                        out.put(d.code(), s.strip());
                    }
                }
                case "COORD" -> {
                    // 只接受原文里写出的坐标文字，由本服务解析；模型换算的数字不用
                    Coords.Parsed c = Coords.fromText(v instanceof Map<?, ?> cm ? cm.get("text") : v, source);
                    if (c != null) {
                        out.put(d.code(), c.value());
                    }
                }
                default -> {
                    if (v instanceof String s && !s.isBlank() && s.strip().length() <= 200) {
                        String t = s.strip();
                        if (d.pattern() != null && !d.pattern().matcher(t).matches()) {
                            // 只差大小写的（如两位国家代码写成小写）改成大写，其余不合格式的丢弃
                            t = d.pattern().matcher(t.toUpperCase(java.util.Locale.ROOT)).matches() ? t.toUpperCase(java.util.Locale.ROOT) : null;
                        }
                        if (t != null) {
                            out.put(d.code(), t);
                        }
                    }
                }
            }
        }
        return out;
    }

    /**
     * 只保留类型合法、能归一的识别码（不合法的识别码会让数据服务拒绝整批写入）。强识别码会直接把提及并到已有实体，
     * 所以值必须在本批原文里出现（忽略大小写和符号），不接受模型按背景知识补的；本体给该类型定义了识别码时只收这些编码。
     */
    public static Map<String, String> identifiers(Set<String> codes, Object raw, String source) {
        Map<String, String> out = new LinkedHashMap<>();
        String src = source == null ? "" : source.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
        if (raw instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (out.size() >= 8 || !(e.getKey() instanceof String k) || e.getValue() == null) {
                    continue;
                }
                if (!codes.isEmpty() && !codes.contains(k.toLowerCase(Locale.ROOT))) {
                    continue;
                }
                String v = String.valueOf(e.getValue()).strip();
                String bare = v.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
                if (bare.isEmpty() || !src.contains(bare)) {
                    continue;
                }
                try {
                    if (!v.isEmpty() && v.length() <= 64 && MatchKeys.identifierKey(k, v) != null) {
                        out.put(k.toLowerCase(Locale.ROOT), v);
                    }
                } catch (IllegalArgumentException ignored) {
                    // 类型不合法：丢弃这一个识别码
                }
            }
        }
        return out;
    }

    // ---------- 关系抽取 ----------

    private StepResult relations(Provider p, StepContext ctx, Duration timeout) {
        OntologyView onto = ontology.version(ctx.ontologyVersion());
        List<Map<String, Object>> mentions = ctx.list("extract.entity", "mentions");
        if (mentions.size() < 2 || onto.relationCodes().isEmpty()) {
            return StepResult.of(Map.of("assertions", List.of()), 0, Map.of(), null);
        }
        Map<String, Map<String, Object>> byRef = new LinkedHashMap<>();
        for (Map<String, Object> m : mentions) {
            byRef.put((String) m.get("ref"), m);
        }
        Map<Integer, String> bySeq = texts(ctx.segments());
        Prompt prompt = prompts.resolve("extract.relation", p.modelFamily());
        List<Map<String, Object>> assertions = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        long units = 0;
        int dropped = 0;
        int mismatched = 0;
        int replaced = 0;
        // 只把含有提及的段落交给模型
        Set<Integer> withMentions = new HashSet<>();
        mentions.forEach(m -> withMentions.add(intOf(m.get("segment_seq"))));
        List<Map<String, Object>> relevant = ctx.segments().stream().filter(s -> withMentions.contains(intOf(s.get("seq")))).toList();
        for (List<Map<String, Object>> chunk : chunks(relevant, RELATION_CHUNK_CHARS)) {
            // 每段只列出本段中的提及：模型只看到本段原文，列出全文的提及只会增加输入，并诱导模型输出本段以外的关系
            String list = mentionList(mentions, seqs(chunk));
            if (list == null) {
                continue;
            }
            String methods = onto.describeMethods();
            Map<String, String> vars = Map.of("relation_types", onto.describeRelations(), "mentions", list,
                    "method_tags", methods.isEmpty() ? "(none)\n" : methods);
            ModelClient.Chat[] holder = new ModelClient.Chat[1];
            Map<String, Object> o = chatJson(p, prompt, vars, numbered(chunk), timeout, holder);
            units += holder[0].tokens();
            for (Map<String, Object> a : items(o, "assertions")) {
                String subject = a.get("subject") instanceof String s ? s : null;
                String object = a.get("object") instanceof String s ? s : null;
                String type = a.get("type") instanceof String s ? s : null;
                Integer seq = intOf(a.get("seq"));
                if (subject == null || object == null || subject.equals(object) || !byRef.containsKey(subject)
                        || !byRef.containsKey(object) || !onto.relationType(type)) {
                    dropped++;
                    continue;
                }
                // 主客体类型不符合本体约束：丢弃（数据服务写入时也会拒绝）
                if (!onto.allows(type, (String) byRef.get(subject).get("entity_type"), (String) byRef.get(object).get("entity_type"))) {
                    mismatched++;
                    continue;
                }
                if (seq == null || !bySeq.containsKey(seq)) {
                    seq = intOf(byRef.get(subject).get("segment_seq"));
                }
                if (!seen.add(subject + ">" + type + ">" + object)) {
                    continue;
                }
                // 片段只取原文（评审 Z38）：模型的片段只用来定位，原文中找不到时改用主客体提及所在的句子
                String hint = a.get("snippet") instanceof String s ? cut(s.strip(), 1000) : null;
                SnippetLocator.Located loc = SnippetLocator.locate(bySeq.get(seq), hint,
                        span(byRef.get(subject), seq), span(byRef.get(object), seq));
                if (loc != null && !loc.exact() && hint != null && !hint.isBlank()) {
                    replaced++;
                }
                String snippet = loc == null ? null : loc.text();
                Map<String, Object> as = new LinkedHashMap<>();
                as.put("subject_ref", subject);
                as.put("object_ref", object);
                as.put("relation_type", type);
                as.put("segment_seq", seq);
                as.put("snippet", snippet);
                if (loc != null) {
                    as.put("snippet_start", loc.start());
                    as.put("snippet_end", loc.end());
                }
                List<String> tags = methodTags(onto, a.get("methods"));
                if (!tags.isEmpty()) {
                    as.put("method_tags", tags);
                }
                as.put("confidence", confidence(a.get("confidence")));
                assertions.add(as);
            }
        }
        return StepResult.of(Map.of("assertions", assertions), units,
                Map.of("dropped", dropped, "type_mismatch", mismatched, "snippet_replaced", replaced), prompt.version());
    }

    /** 断言的手法标签：只保留本体词表里的编码，去重，最多 3 个。 */
    static List<String> methodTags(OntologyView onto, Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> l) {
            for (Object o : l) {
                String c = o instanceof String s ? s.strip() : null;
                if (onto.methodTag(c) && !out.contains(c) && out.size() < 3) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /** 提及在指定分段中的位置；不在该分段时为 null。 */
    private static int[] span(Map<String, Object> mention, Integer seq) {
        if (mention == null || seq == null || !seq.equals(intOf(mention.get("segment_seq")))) {
            return null;
        }
        Integer s = intOf(mention.get("char_start"));
        Integer e = intOf(mention.get("char_end"));
        return s == null || e == null ? null : new int[] {s, e};
    }

    // ---------- 向量化 ----------

    private StepResult embed(Provider p, StepContext ctx, Duration timeout) {
        List<Map<String, Object>> segments = ctx.segments();
        List<Map<String, Object>> out = new ArrayList<>();
        long units = 0;
        for (int i = 0; i < segments.size(); i += EMBED_BATCH) {
            List<Map<String, Object>> batch = segments.subList(i, Math.min(segments.size(), i + EMBED_BATCH));
            ModelClient.Embeddings e = models.embed(p, p.embedInputs(batch.stream().map(s -> String.valueOf(s.get("text"))).toList(),
                    com.basira.model.provider.Provider.EmbedInput.DOCUMENT), timeout);
            units += e.tokens();
            for (int j = 0; j < batch.size(); j++) {
                float[] v = e.vectors().get(j);
                List<Float> vec = new ArrayList<>(v.length);
                for (float f : v) {
                    if (!Float.isFinite(f)) {
                        throw ModelCallException.invalidOutput("non-finite embedding");
                    }
                    vec.add(f);
                }
                out.add(Map.of("segment_seq", batch.get(j).get("seq"), "model_name", p.modelName(), "vector", vec));
            }
        }
        return StepResult.of(Map.of("embeddings", out), units, Map.of(), null);
    }

    // ---------- 摘要 ----------

    private StepResult summarizeStep(Provider p, StepContext ctx, Duration timeout) {
        StringBuilder text = new StringBuilder();
        for (Map<String, Object> s : ctx.segments()) {
            if (text.length() > CHUNK_CHARS * 2) {
                break;
            }
            text.append(s.get("text")).append('\n');
        }
        if (text.isEmpty()) {
            return StepResult.skip("empty");
        }
        String target = ctx.params().get("target") instanceof String t ? t : props.getTranslateTarget();
        Map.Entry<String, long[]> r = summarize(p, text.toString(), target, 5, timeout);
        return StepResult.of(Map.of("summary", r.getKey(), "language", target), r.getValue()[0], Map.of(),
                (int) r.getValue()[1]);
    }

    /** @return 摘要文本，以及 [令牌数, 提示词版本] */
    public Map.Entry<String, long[]> summarize(Provider p, String text, String target, int sentences, Duration timeout) {
        Prompt prompt = prompts.resolve("summarize", p.modelFamily());
        ModelClient.Chat[] holder = new ModelClient.Chat[1];
        Map<String, Object> o = chatJson(p, prompt, Map.of("target_language", languageName(target), "max_sentences", String.valueOf(sentences)),
                text, timeout, holder);
        if (!(o.get("summary") instanceof String s) || s.isBlank()) {
            throw ModelCallException.invalidOutput("summary missing");
        }
        return Map.entry(s.strip(), new long[] {holder[0].tokens(), prompt.version()});
    }

    /** 事实检测的一条声明：对照材料编号（S1…）只取给定的。 */
    public record Claim(String claim, List<String> supportedBy, List<String> contradictedBy, String note) {
    }

    /**
     * 事实检测（doc/事实检测设计.md）：提取文章的关键事实声明，逐条判断哪些对照材料支持、哪些矛盾。
     * 引用不存在的编号丢弃；同一篇既支持又矛盾时按矛盾；没有有效声明时视为输出无效。
     * @return 声明，以及 [令牌数, 提示词版本]
     */
    public Map.Entry<List<Claim>, long[]> factCheck(Provider p, String material, Set<String> refs, String target, Duration timeout) {
        Prompt prompt = prompts.resolve("factcheck", p.modelFamily());
        ModelClient.Chat[] holder = new ModelClient.Chat[1];
        Map<String, Object> o = chatJson(p, prompt, Map.of("target_language", languageName(target), "max_claims", "6"), material, timeout, holder);
        List<Claim> out = new ArrayList<>();
        for (Map<String, Object> c : items(o, "claims")) {
            if (!(c.get("claim") instanceof String text) || text.isBlank() || out.size() >= 6) {
                continue;
            }
            List<String> against = refs(c.get("contradicted_by"), refs);
            List<String> support = refs(c.get("supported_by"), refs).stream().filter(r -> !against.contains(r)).toList();
            String note = c.get("note") instanceof String n && !n.isBlank() ? clip(n.strip(), 300) : null;
            out.add(new Claim(clip(text.strip(), 400), support, against, note));
        }
        if (out.isEmpty()) {
            throw ModelCallException.invalidOutput("no claims");
        }
        return Map.entry(out, new long[] {holder[0].tokens(), prompt.version()});
    }

    private static List<String> refs(Object v, Set<String> allowed) {
        if (!(v instanceof List<?> l)) {
            return List.of();
        }
        return l.stream().filter(x -> x instanceof String s && allowed.contains(s.strip())).map(x -> ((String) x).strip()).distinct().toList();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    /** 同步短文本翻译：@return 译文，以及 [令牌数, 提示词版本] */
    public Map.Entry<String, long[]> translateText(Provider p, String text, String target, Duration timeout) {
        Prompt prompt = prompts.resolve("translate", p.modelFamily());
        List<Map<String, Object>> segs = Texts.segment(text);
        Map<Integer, String> out = new LinkedHashMap<>();
        long tokens = 0;
        for (List<Map<String, Object>> chunk : chunks(segs)) {
            ModelClient.Chat[] holder = new ModelClient.Chat[1];
            Map<String, Object> o = chatJson(p, prompt, Map.of("target_language", languageName(target), "source_language", "auto"),
                    numbered(chunk), timeout, holder);
            tokens += holder[0].tokens();
            Set<Integer> expected = seqs(chunk);
            for (Map<String, Object> item : items(o, "segments")) {
                Integer seq = intOf(item.get("seq"));
                if (seq != null && expected.contains(seq) && item.get("text") instanceof String tx) {
                    out.put(seq, tx.strip());
                }
            }
            if (!out.keySet().containsAll(expected)) {
                throw ModelCallException.invalidOutput("translation incomplete");
            }
        }
        return Map.entry(String.join("\n\n", out.values()), new long[] {tokens, prompt.version()});
    }

    // ---------- 写入机器层 ----------

    private StepResult store(StepContext ctx) {
        Map<String, Object> results = assemble(ctx);
        try {
            Map<String, Object> r = data.putMachineResults(ctx.orgId(), ctx.assetId(), ctx.jobId(), results);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("counts", Map.of("segments", ((List<?>) results.get("segments")).size(),
                    "mentions", ((List<?>) results.get("mentions")).size(),
                    "assertions", ((List<?>) results.get("assertions")).size(),
                    "embeddings", ((List<?>) results.get("embeddings")).size()));
            out.put("superseded_tasks", r.getOrDefault("superseded_tasks", List.of()));
            return StepResult.of(out, 0, Map.of(), null);
        } catch (DataClient.NotFound e) {
            throw new ModelCallException("ASSET_GONE", "asset is no longer available", false, false);
        } catch (com.basira.sdk.core.error.BasiraException e) {
            // 数据服务拒绝了这份结果（400/422 等）：重试也不会成功，以数据服务的错误码结束，便于排查
            if (e.details().get("status") instanceof Integer st && st / 100 == 4 && st != 408 && st != 429) {
                Object code = e.details().get("code");
                throw new ModelCallException("DATA_REJECTED", "data service rejected results: " + st + " " + code, false, false);
            }
            throw e;
        }
    }

    /**
     * 按《数据知识服务详细设计》10.3 的格式组装机器结果。数据服务的一次写入只有一个模型标识，
     * 这里填写流水线和本体版本；每一步的提供方、模型、提示词版本记录在作业步骤中（第 14 章）。
     */
    public static Map<String, Object> assemble(StepContext ctx) {
        String docLang = ctx.detectedLanguage();
        Map<Integer, String> segLang = new HashMap<>();
        for (Map<String, Object> s : ctx.<Map<String, Object>>list("lang.detect", "segments")) {
            segLang.put(intOf(s.get("seq")), (String) s.get("language"));
        }
        Map<Integer, String> translations = new HashMap<>();
        for (Map<String, Object> s : ctx.<Map<String, Object>>list("translate", "segments")) {
            translations.put(intOf(s.get("seq")), (String) s.get("text"));
        }
        String target = ctx.output("translate").get("target") instanceof String t ? t : null;
        // 各语言的译文：seq → {语言: 译文}；旧格式的输出只有主译文
        Map<Integer, Map<String, String>> allTranslations = new HashMap<>();
        if (ctx.output("translate").get("translations") instanceof Map<?, ?> byLang) {
            byLang.forEach((lang, list) -> {
                if (list instanceof List<?> items) {
                    for (Object o : items) {
                        if (o instanceof Map<?, ?> it && it.get("text") instanceof String tx) {
                            allTranslations.computeIfAbsent(intOf(it.get("seq")), k -> new LinkedHashMap<>()).put(String.valueOf(lang), tx);
                        }
                    }
                }
            });
        } else if (target != null) {
            translations.forEach((seq, tx) -> allTranslations.computeIfAbsent(seq, k -> new LinkedHashMap<>()).put(target, tx));
        }
        List<Map<String, Object>> turns = ctx.list("diarize", "turns");
        Map<String, Integer> perSpeaker = new LinkedHashMap<>();
        List<Map<String, Object>> segments = new ArrayList<>();
        for (Map<String, Object> s : ctx.segments()) {
            Integer seq = intOf(s.get("seq"));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("seq", seq);
            m.put("start_ms", s.get("start_ms"));
            m.put("end_ms", s.get("end_ms"));
            if (s.get("page") != null) {
                m.put("page", s.get("page"));
            }
            m.put("text", s.get("text"));
            m.put("language", segLang.getOrDefault(seq, docLang));
            m.put("confidence", s.get("confidence"));
            // 文字来源：text（文字层、正文）、ocr（扫描页识别）、ocr_image（图片中的文字）
            if (s.get("origin") instanceof String origin) {
                m.put("origin", origin);
            }
            if (translations.containsKey(seq)) {
                m.put("translation", translations.get(seq));
                m.put("translation_lang", target);
            }
            if (allTranslations.containsKey(seq)) {
                m.put("translations", allTranslations.get(seq));
            }
            String speaker = turns.isEmpty() ? (String) s.get("speaker_label") : speakerOf(s, turns);
            m.put("speaker_label", speaker);
            if (speaker != null) {
                perSpeaker.merge(speaker, 1, Integer::sum);
            }
            segments.add(m);
        }
        Map<String, Object> results = new LinkedHashMap<>();
        results.put("model_name", cut("pipeline:" + ctx.pipelineCode(), 64));
        results.put("model_version", cut("v" + ctx.pipelineVersion() + "/ontology-" + ctx.ontologyVersion(), 32));
        results.put("segments", segments);
        results.put("mentions", ctx.list("extract.entity", "mentions"));
        results.put("assertions", ctx.list("extract.relation", "assertions"));
        results.put("embeddings", ctx.list("embed", "embeddings"));
        results.put("speakers", speakers(ctx, turns, perSpeaker));
        if (!ctx.history().isEmpty()) {
            results.put("processing", Map.of("steps", ctx.history()));
        }
        return results;
    }

    /** 说话人：说话时长、转写段数、声音相似的候选。 */
    private static List<Map<String, Object>> speakers(StepContext ctx, List<Map<String, Object>> turns, Map<String, Integer> perSpeaker) {
        Map<String, Long> spoken = new LinkedHashMap<>();
        for (Map<String, Object> t : turns) {
            spoken.merge((String) t.get("speaker"),
                    ((Number) t.get("end_ms")).longValue() - ((Number) t.get("start_ms")).longValue(), Long::sum);
        }
        // 按人工修订重新处理：说话人（含说话时长、声音相似的候选）沿用修订前的结果，转写段数按修订重新计算
        Map<String, Object> candidates = new HashMap<>();
        for (Map<String, Object> v : ctx.<Map<String, Object>>list("transcript.load", "speakers")) {
            String label = (String) v.get("speaker");
            if (label != null) {
                spoken.putIfAbsent(label, v.get("total_ms") instanceof Number n ? n.longValue() : null);
                candidates.put(label, v.get("candidates"));
            }
        }
        perSpeaker.keySet().forEach(k -> spoken.putIfAbsent(k, null));
        for (Map<String, Object> v : ctx.<Map<String, Object>>list("voiceprint.extract", "speakers")) {
            candidates.put((String) v.get("speaker"), v.get("candidates"));
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, Long> e : spoken.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("label", cut(e.getKey(), 32));
            m.put("total_ms", e.getValue());
            m.put("segment_count", perSpeaker.getOrDefault(e.getKey(), 0));
            m.put("candidates", candidates.getOrDefault(e.getKey(), List.of()));
            out.add(m);
        }
        return out;
    }

    // ---------- 公共 ----------

    /** 调用大模型并解析 JSON；输出不合格时重试一次（4.1）。 */
    private Map<String, Object> chatJson(Provider p, Prompt prompt, Map<String, String> vars, String material,
                                         Duration timeout, ModelClient.Chat[] last) {
        ModelCallException failure = null;
        long tokens = 0;
        for (int attempt = 0; attempt < 2; attempt++) {
            PromptStore.Rendered r = PromptStore.render(prompt, vars, material);
            ModelClient.Chat c = models.chat(p, r.system(), r.user(), null, timeout);
            tokens += c.tokens();
            last[0] = new ModelClient.Chat(c.text(), tokens);
            try {
                return JsonOutput.parse(json, c.text());
            } catch (ModelCallException e) {
                failure = e;
            }
        }
        throw failure;
    }

    private static String numbered(List<Map<String, Object>> segments) {
        StringBuilder b = new StringBuilder();
        for (Map<String, Object> s : segments) {
            b.append("[").append(s.get("seq")).append("] ").append(s.get("text")).append("\n");
        }
        return b.toString();
    }

    /** 关系抽取提示词中的提及列表：只含给定分段中的提及；不足两个时为 null（这一段不必调用模型）。 */
    public static String mentionList(List<Map<String, Object>> mentions, Set<Integer> segmentSeqs) {
        StringBuilder list = new StringBuilder();
        int n = 0;
        for (Map<String, Object> m : mentions) {
            if (!segmentSeqs.contains(intOf(m.get("segment_seq")))) {
                continue;
            }
            n++;
            list.append(m.get("ref")).append(" | segment ").append(m.get("segment_seq")).append(" | ")
                    .append(m.get("entity_type")).append(" | ").append(oneLine(String.valueOf(m.get("text")))).append('\n');
        }
        return n < 2 ? null : list.toString();
    }

    private static List<List<Map<String, Object>>> chunks(List<Map<String, Object>> segments) {
        return chunks(segments, CHUNK_CHARS);
    }

    public static List<List<Map<String, Object>>> chunks(List<Map<String, Object>> segments, int maxChars) {
        List<List<Map<String, Object>>> out = new ArrayList<>();
        List<Map<String, Object>> cur = new ArrayList<>();
        int size = 0;
        for (Map<String, Object> s : segments) {
            int len = String.valueOf(s.get("text")).length();
            if (!cur.isEmpty() && size + len > maxChars) {
                out.add(cur);
                cur = new ArrayList<>();
                size = 0;
            }
            cur.add(s);
            size += len;
        }
        if (!cur.isEmpty()) {
            out.add(cur);
        }
        return out;
    }

    private static Set<Integer> seqs(List<Map<String, Object>> segments) {
        Set<Integer> s = new HashSet<>();
        segments.forEach(x -> s.add(intOf(x.get("seq"))));
        return s;
    }

    private static Map<Integer, String> texts(List<Map<String, Object>> segments) {
        Map<Integer, String> m = new HashMap<>();
        segments.forEach(s -> m.put(intOf(s.get("seq")), String.valueOf(s.get("text"))));
        return m;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> o, String key) {
        if (!(o.get(key) instanceof List<?> l)) {
            throw ModelCallException.invalidOutput("output has no " + key + " list");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object x : l) {
            if (x instanceof Map<?, ?> m) {
                out.add((Map<String, Object>) m);
            }
        }
        return out;
    }

    static Integer intOf(Object o) {
        if (o instanceof Number n) {
            return n.intValue();
        }
        if (o instanceof String s && s.matches("\\d{1,6}")) {
            return Integer.parseInt(s);
        }
        return null;
    }

    private static double confidence(Object o) {
        double d = o instanceof Number n ? n.doubleValue() : 0.5;
        return Double.isFinite(d) ? Math.max(0, Math.min(1, d)) : 0.5;
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String oneLine(String s) {
        return cut(s.replaceAll("\\s+", " "), 200);
    }
}
