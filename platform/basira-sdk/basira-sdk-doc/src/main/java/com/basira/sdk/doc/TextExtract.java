package com.basira.sdk.doc;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.text.PDFTextStripper;

/**
 * 从 PDF、Word（.docx）中提取正文，按页（PDF）或段落（Word）返回。
 * <ul>
 *   <li>PDF：PDFBox 按阅读顺序提取（含从右到左的阿拉伯文），再做 NFKC 规范化，把阿拉伯文连写形式还原为基本字母，便于检索。
 *       版面换行按行宽重排成段落（见 {@link #reflow}）。扫描件（或个别页）没有文本层，这些页由 {@link Result#pagesWithoutText()}
 *       给出，交给 OCR（{@link OcrImages}）。加密文档报 {@link Failure.Kind#ENCRYPTED}。</li>
 *   <li>Word：直接读取 {@code word/document.xml}（不解析 DTD、不展开外部实体），限制解压后的大小，防止压缩炸弹。
 *       旧的 .doc 格式不支持。</li>
 * </ul>
 */
public final class TextExtract {

    public static final String PDF = "application/pdf";
    public static final String DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";

    /** document.xml 解压后的上限。 */
    static final long MAX_XML_BYTES = 64L * 1024 * 1024;
    /** 提取文本总长度上限（字符）。超过时截断并标记。 */
    static final int MAX_CHARS = 2_000_000;

    private TextExtract() {
    }

    /** 一个片段：PDF 为一页（{@code page} 从 1 开始），Word 为一个段落（{@code page} 为 null）。 */
    public record Part(Integer page, String text) {
    }

    /** 每份文档最多交给文字识别的内嵌图片数。 */
    static final int MAX_IMAGES = 50;

    /**
     * 文档中值得识别的一张内嵌图片：{@code ref} 用于识别时取出图片（{@link OcrImages#embedded}），
     * 识别结果放在第 {@code afterPart} 个片段之后（PDF 为该页文字之后，Word 为图片所在段落之后），{@code page} 为 PDF 页码。
     */
    public record EmbeddedImage(String ref, Integer page, int afterPart) {
    }

    /**
     * @param truncated 文本超过上限被截断
     * @param images    值得识别的内嵌图片（有文字层的 PDF 页中的图表、截图，Word 中插入的图片），最多 {@link #MAX_IMAGES} 张
     */
    public record Result(List<Part> parts, int pages, boolean truncated, List<EmbeddedImage> images) {

        public Result(List<Part> parts, int pages, boolean truncated) {
            this(parts, pages, truncated, List.of());
        }

        /** PDF 中没有文本层的页（扫描页），从 1 开始；Word 为空。 */
        public List<Integer> pagesWithoutText() {
            java.util.Set<Integer> has = new java.util.HashSet<>();
            for (Part p : parts) {
                if (p.page() == null) {
                    return List.of();
                }
                has.add(p.page());
            }
            List<Integer> out = new ArrayList<>();
            for (int i = 1; i <= pages && !truncated; i++) {
                if (!has.contains(i)) {
                    out.add(i);
                }
            }
            return out;
        }

        public String text() {
            StringBuilder sb = new StringBuilder();
            for (Part p : parts) {
                if (!sb.isEmpty()) {
                    sb.append("\n\n");
                }
                sb.append(p.text());
            }
            return sb.toString();
        }
    }

    public static final class Failure extends RuntimeException {
        public enum Kind { ENCRYPTED, CORRUPT, TOO_LARGE, UNSUPPORTED }

        private final Kind kind;

        public Failure(Kind kind, String message, Throwable cause) {
            super(message, cause);
            this.kind = kind;
        }

        public Kind kind() {
            return kind;
        }
    }

    public static boolean supports(String mime) {
        return PDF.equals(mime) || DOCX.equals(mime);
    }

    public static Result extract(String mime, byte[] content) {
        if (PDF.equals(mime)) {
            return pdf(content);
        }
        if (DOCX.equals(mime)) {
            return docx(content);
        }
        throw new Failure(Failure.Kind.UNSUPPORTED, "Unsupported format: " + mime, null);
    }

    // ---------------------------------------------------------------- PDF

    public static Result pdf(byte[] content) {
        // 大文件缓存到临时文件，不占用堆内存
        try (PDDocument doc = Loader.loadPDF(content, "", null, null, IOUtils.createTempFileOnlyStreamCache())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            stripper.setLineSeparator("\n");
            stripper.setParagraphEnd(PARAGRAPH);
            int pages = doc.getNumberOfPages();
            List<Part> parts = new ArrayList<>();
            int total = 0;
            boolean truncated = false;
            for (int i = 1; i <= pages; i++) {
                stripper.setStartPage(i);
                stripper.setEndPage(i);
                String t = normalize(reflow(stripper.getText(doc)));
                if (t.isEmpty()) {
                    continue;
                }
                if (total + t.length() > MAX_CHARS) {
                    t = t.substring(0, Math.max(0, MAX_CHARS - total));
                    truncated = true;
                }
                parts.add(new Part(i, t));
                total += t.length();
                if (truncated) {
                    break;
                }
            }
            return new Result(parts, pages, truncated, pdfImages(doc, parts));
        } catch (InvalidPasswordException e) {
            throw new Failure(Failure.Kind.ENCRYPTED, "PDF is password protected", e);
        } catch (IOException e) {
            throw new Failure(Failure.Kind.CORRUPT, "Cannot read PDF: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- Word

    /**
     * 有文字层的页中值得识别的图片（见 {@link PdfImages}）；同一张图出现在两页以上的（页眉 logo、水印）不要。
     * 图片读取失败不影响文字提取。
     */
    static List<EmbeddedImage> pdfImages(PDDocument doc, List<Part> parts) {
        Map<Integer, Integer> lastPart = new java.util.LinkedHashMap<>();
        for (int i = 0; i < parts.size(); i++) {
            lastPart.put(parts.get(i).page(), i + 1);
        }
        List<PdfImages.Found> found = new ArrayList<>();
        Map<org.apache.pdfbox.cos.COSBase, Integer> pagesOf = new java.util.IdentityHashMap<>();
        for (int page : lastPart.keySet()) {
            try {
                for (PdfImages.Found f : PdfImages.onPage(doc, page)) {
                    found.add(f);
                    pagesOf.merge(f.key(), 1, Integer::sum);
                }
            } catch (IOException | RuntimeException e) {
                // 这一页的图片读不出：跳过
            }
        }
        List<EmbeddedImage> out = new ArrayList<>();
        for (PdfImages.Found f : found) {
            if (pagesOf.get(f.key()) == 1 && out.size() < MAX_IMAGES) {
                out.add(new EmbeddedImage("pdf:" + f.page() + ":" + f.index(), f.page(), lastPart.get(f.page())));
            }
        }
        return out;
    }

    public static Result docx(byte[] content) {
        byte[] xml = null;
        byte[] rels = null;
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(content))) {
            ZipEntry e;
            while ((e = zip.getNextEntry()) != null && (xml == null || rels == null)) {
                if ("word/document.xml".equals(e.getName())) {
                    xml = readLimited(zip, MAX_XML_BYTES);
                } else if ("word/_rels/document.xml.rels".equals(e.getName())) {
                    rels = readLimited(zip, MAX_XML_BYTES);
                }
            }
        } catch (IOException e) {
            throw new Failure(Failure.Kind.CORRUPT, "Cannot read Word document: " + e.getMessage(), e);
        }
        if (xml == null) {
            throw new Failure(Failure.Kind.CORRUPT, "Not a Word document (word/document.xml missing)", null);
        }
        XMLInputFactory f = XMLInputFactory.newFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        Map<String, String> media = rels == null ? Map.of() : imageTargets(f, rels);
        List<Part> parts = new ArrayList<>();
        List<EmbeddedImage> images = new ArrayList<>();
        java.util.Set<String> seenImages = new java.util.HashSet<>();
        java.util.ArrayDeque<List<String>> pending = new java.util.ArrayDeque<>();   // 各层段落中出现的图片
        int total = 0;
        boolean truncated = false;
        try {
            XMLStreamReader r = f.createXMLStreamReader(new ByteArrayInputStream(xml));
            java.util.ArrayDeque<StringBuilder> stack = new java.util.ArrayDeque<>();   // 文本框中的段落嵌套在段落内
            boolean inText = false;
            int depthDeleted = 0;
            while (r.hasNext()) {
                int ev = r.next();
                if (ev == XMLStreamConstants.START_ELEMENT) {
                    String n = r.getLocalName();
                    switch (n) {
                        case "p" -> {
                            stack.push(new StringBuilder());
                            pending.push(new ArrayList<>());
                        }
                        // 插入的图片：DrawingML 的 a:blip（r:embed），旧格式 VML 的 v:imagedata（r:id）
                        case "blip", "imagedata" -> {
                            String id = relId(r, "blip".equals(n) ? "embed" : "id");
                            String target = id == null ? null : media.get(id);
                            if (target != null && depthDeleted == 0 && seenImages.add(target)) {
                                if (pending.isEmpty()) {
                                    if (images.size() < MAX_IMAGES) {
                                        images.add(new EmbeddedImage("docx:" + target, null, parts.size()));
                                    }
                                } else {
                                    pending.peek().add(target);
                                }
                            }
                        }
                        case "t" -> inText = depthDeleted == 0;
                        case "tab" -> append(stack.peek(), "\t");
                        case "br", "cr" -> append(stack.peek(), "\n");
                        case "del" -> depthDeleted++;            // 修订中删除的内容不计入
                        default -> { }
                    }
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    String n = r.getLocalName();
                    if ("t".equals(n)) {
                        inText = false;
                    } else if ("del".equals(n)) {
                        depthDeleted--;
                    } else if ("p".equals(n) && !stack.isEmpty()) {
                        String t = normalize(stack.pop().toString());
                        if (!t.isEmpty() && !truncated) {
                            if (total + t.length() > MAX_CHARS) {
                                t = t.substring(0, Math.max(0, MAX_CHARS - total));
                                truncated = true;
                            }
                            parts.add(new Part(null, t));
                            total += t.length();
                        }
                        // 段落中的图片放在该段落之后（嵌套在外层段落中时一并交给外层，位置在外层段落之后）
                        List<String> here = pending.isEmpty() ? List.of() : pending.pop();
                        if (!pending.isEmpty()) {
                            pending.peek().addAll(here);
                        } else {
                            for (String target : here) {
                                if (images.size() < MAX_IMAGES) {
                                    images.add(new EmbeddedImage("docx:" + target, null, parts.size()));
                                }
                            }
                        }
                    }
                } else if ((ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA) && inText) {
                    append(stack.peek(), r.getText());
                }
            }
        } catch (XMLStreamException e) {
            throw new Failure(Failure.Kind.CORRUPT, "Malformed Word document: " + e.getMessage(), e);
        }
        return new Result(parts, 0, truncated, images);
    }

    /** 关系文件中的图片：关系编号 → 包内路径（{@code word/media/image1.png}）。外部链接的图片不算。 */
    private static Map<String, String> imageTargets(XMLInputFactory f, byte[] rels) {
        Map<String, String> out = new java.util.HashMap<>();
        try {
            XMLStreamReader r = f.createXMLStreamReader(new ByteArrayInputStream(rels));
            while (r.hasNext()) {
                if (r.next() == XMLStreamConstants.START_ELEMENT && "Relationship".equals(r.getLocalName())) {
                    String type = r.getAttributeValue(null, "Type");
                    String target = r.getAttributeValue(null, "Target");
                    String mode = r.getAttributeValue(null, "TargetMode");
                    if (type != null && type.endsWith("/image") && target != null && !"External".equals(mode)) {
                        String path = target.startsWith("/") ? target.substring(1) : "word/" + target;
                        if (!path.contains("..")) {
                            out.put(r.getAttributeValue(null, "Id"), path);
                        }
                    }
                }
            }
        } catch (XMLStreamException e) {
            return Map.of(); // 关系文件损坏：只提取文字
        }
        return out;
    }

    private static String relId(XMLStreamReader r, String local) {
        for (int i = 0; i < r.getAttributeCount(); i++) {
            if (local.equals(r.getAttributeLocalName(i)) && r.getAttributeNamespace(i) != null
                    && r.getAttributeNamespace(i).contains("relationships")) {
                return r.getAttributeValue(i);
            }
        }
        return null;
    }

    private static void append(StringBuilder sb, String s) {
        if (sb != null) {
            sb.append(s);
        }
    }

    private static byte[] readLimited(InputStream in, long max) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        int n;
        while ((n = in.read(buf)) > 0) {
            total += n;
            if (total > max) {
                throw new Failure(Failure.Kind.TOO_LARGE, "Word document content exceeds " + max + " bytes", null);
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /** 只对兼容字符做 NFKC：拉丁连字、阿拉伯文连写形式（→ 基本字母）。中文全角标点保持原样。 */
    private static final java.util.regex.Pattern COMPAT = java.util.regex.Pattern.compile("[\\uFB00-\\uFDFF\\uFE70-\\uFEFE]+");
    /** PDFBox 识别出的段落结束标记（段落分隔符，原文中不会出现）。 */
    static final String PARAGRAPH = "\u2029";
    private static final java.util.regex.Pattern CJK = java.util.regex.Pattern.compile(
            "[\\p{IsHan}\\p{IsHiragana}\\p{IsKatakana}\\u3000-\\u303F\\uFF01-\\uFF60\\u2018\\u2019\\u201C\\u201D]");

    /**
     * 把一页的版面换行重排成段落：一行接近本页最长行的宽度，说明是排版折行，与下一行连起来（两边都是中日文时不加空格，
     * 否则加一个空格）；较短的行（标题、段落最后一行）之后另起一段。PDFBox 识别的段落在多数段落不止一行时才采用
     * （中文版面常把每一行都识别成一段）。段落之间用空行分隔。
     */
    static String reflow(String page) {
        List<List<String>> paras = new ArrayList<>();
        for (String p : page.split(PARAGRAPH)) {
            List<String> lines = new ArrayList<>();
            for (String l : p.split("\n")) {
                if (!l.isBlank()) {
                    lines.add(l.strip());
                }
            }
            if (!lines.isEmpty()) {
                paras.add(lines);
            }
        }
        long single = paras.stream().filter(p -> p.size() == 1).count();
        boolean trust = paras.size() > 1 && single < 0.8 * paras.size();
        if (!trust) {
            List<String> all = new ArrayList<>();
            paras.forEach(all::addAll);
            paras = all.isEmpty() ? List.of() : List.of(all);
        }
        int max = 0;
        for (List<String> p : paras) {
            for (String l : p) {
                max = Math.max(max, width(l));
            }
        }
        StringBuilder out = new StringBuilder();
        for (List<String> p : paras) {
            if (!out.isEmpty()) {
                out.append("\n\n");
            }
            for (int i = 0; i < p.size(); i++) {
                String l = p.get(i);
                out.append(l);
                if (i + 1 < p.size()) {
                    boolean wrapped = max >= 30 && width(l) >= 0.85 * max;
                    out.append(!wrapped ? "\n\n" : cjk(l.codePointBefore(l.length())) && cjk(p.get(i + 1).codePointAt(0)) ? "" : " ");
                }
            }
        }
        return out.toString();
    }

    /** 把同一段落的若干行连起来（OCR 的版面块）：两边都是中日文时直接相连，否则加一个空格。 */
    public static String joinLines(List<String> lines) {
        StringBuilder out = new StringBuilder();
        for (String raw : lines) {
            String l = raw == null ? "" : raw.strip();
            if (l.isEmpty()) {
                continue;
            }
            if (!out.isEmpty()) {
                out.append(cjk(out.codePointBefore(out.length())) && cjk(l.codePointAt(0)) ? "" : " ");
            }
            out.append(l);
        }
        return normalize(out.toString());
    }

    /** 行宽：中日文全角字符按 2、其他按 1 计。 */
    static int width(String s) {
        int w = 0;
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            w += cjk(cp) ? 2 : 1;
        }
        return w;
    }

    private static boolean cjk(int cp) {
        return CJK.matcher(new String(Character.toChars(cp))).matches();
    }

    /** 兼容字符 NFKC（阿拉伯文连写形式 → 基本字母），去掉控制字符，合并多余空白行。 */
    static String normalize(String s) {
        java.util.regex.Matcher m = COMPAT.matcher(s);
        StringBuilder b = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(b, java.util.regex.Matcher.quoteReplacement(Normalizer.normalize(m.group(), Normalizer.Form.NFKC)));
        }
        m.appendTail(b);
        String t = b.toString()
                .replaceAll("[\\p{Cc}&&[^\\n\\t]]", "")
                .replaceAll("[ \\t]+\\n", "\n")
                .replaceAll("\\n{3,}", "\n\n");
        return t.strip();
    }
}
