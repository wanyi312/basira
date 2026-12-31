package com.basira.sdk.doc;

import com.ibm.icu.text.ArabicShaping;
import com.ibm.icu.text.ArabicShapingException;
import com.ibm.icu.text.Bidi;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;

/**
 * PDF 中的多语言文字排版。PDFBox 只按字符画字形，不做 OpenType 字形替换和双向文字排序，这里补上：
 * <ol>
 *   <li><b>阿拉伯文连写</b>：用 ICU 把字母换成首、中、尾、独立形式和 lam-alef 连字（Unicode 表现形式 FB50–FEFF），
 *       字体需要包含这些字形（Noto Naskh Arabic 包含）。</li>
 *   <li><b>双向文字</b>：段落方向取第一个强方向字符；先按逻辑顺序断行，再把每行按 Unicode 双向算法重排为显示顺序
 *       （括号等成对符号做镜像）。从右到左的段落右对齐。</li>
 *   <li><b>字体回退</b>：按配置顺序为每个字符选择第一个包含它的字体（例如先 Noto Sans SC，再 Noto Naskh Arabic），
 *       一行分成若干段分别设置字体；都没有时显示“?”。</li>
 * </ol>
 * 一个实例只用于一个 {@link PDDocument}（字体嵌入在该文档中），不是线程安全的。
 */
public final class PdfText {

    /** 一行中使用同一字体的一段文字（已是显示顺序）。 */
    public record Run(PDFont font, String text) {
    }

    /** 一行：显示顺序的若干段，宽度以 1/1000 字号为单位，{@code rtl} 表示段落从右到左（右对齐）。 */
    public record Line(List<Run> runs, float units, boolean rtl) {
        public float width(float size) {
            return units / 1000 * size;
        }
    }

    private static final ArabicShaping SHAPER = new ArabicShaping(
            ArabicShaping.LETTERS_SHAPE | ArabicShaping.TEXT_DIRECTION_LOGICAL | ArabicShaping.LENGTH_GROW_SHRINK);

    private final List<PDFont> fonts;
    private final List<Map<Integer, Boolean>> encodable = new ArrayList<>();
    private final Map<Integer, Float> widths = new HashMap<>();

    /** @param fonts 回退顺序；为空时只用内置的 Helvetica（只能显示 ASCII）。 */
    public PdfText(List<PDFont> fonts) {
        List<PDFont> list = new ArrayList<>(fonts);
        list.add(new PDType1Font(Standard14Fonts.FontName.HELVETICA));
        this.fonts = List.copyOf(list);
        for (int i = 0; i < this.fonts.size(); i++) {
            encodable.add(new HashMap<>());
        }
    }

    /** 加载字体文件（TrueType 轮廓的 TTF/OTF）并嵌入到文档中（只嵌入用到的字形）。空路径和不存在的文件被忽略。 */
    public static PdfText load(PDDocument doc, List<String> fontFiles) throws IOException {
        List<PDFont> fonts = new ArrayList<>();
        for (String f : fontFiles == null ? List.<String>of() : fontFiles) {
            if (f != null && !f.isBlank() && new File(f.trim()).isFile()) {
                fonts.add(PDType0Font.load(doc, new File(f.trim())));
            }
        }
        return new PdfText(fonts);
    }

    /** 逗号分隔的字体文件列表 → 列表（配置项写法）。 */
    public static List<String> split(String files) {
        List<String> out = new ArrayList<>();
        if (files != null) {
            for (String f : files.split(",")) {
                if (!f.isBlank()) {
                    out.add(f.trim());
                }
            }
        }
        return out;
    }

    /** 段落 → 显示顺序的行，每行宽度不超过 {@code maxWidth}（单个字符超宽时单独成行）。 */
    public List<Line> layout(String paragraph, float size, float maxWidth) {
        String text = paragraph == null ? "" : paragraph.replace('\t', ' ');
        boolean rtl = isRtl(text);
        String shaped = shape(text);
        float limit = maxWidth / size * 1000;
        List<Line> out = new ArrayList<>();
        int start = 0;
        while (start < shaped.length()) {
            int end = start;
            int lastSpace = -1;
            float units = 0;
            while (end < shaped.length()) {
                int cp = shaped.codePointAt(end);
                float w = width(cp);
                if (units + w > limit && end > start) {
                    break;
                }
                if (Character.isWhitespace(cp)) {
                    lastSpace = end;
                }
                units += w;
                end += Character.charCount(cp);
            }
            int next = end;
            // 尽量在空格处断行（空格在行的后半段时）
            if (end < shaped.length() && lastSpace > start && lastSpace - start > (end - start) / 2) {
                end = lastSpace;
                next = lastSpace + 1;
            }
            out.add(visualLine(shaped.substring(start, end).stripTrailing(), rtl));
            start = next;
        }
        if (out.isEmpty()) {
            out.add(new Line(List.of(), 0, rtl));
        }
        return out;
    }

    /**
     * 画一行。{@code left}、{@code width} 是可用区域；从右到左的行右对齐。
     *
     * @return 实际宽度
     */
    public float draw(PDPageContentStream cs, Line line, float size, float left, float width, float baseline) throws IOException {
        float w = line.width(size);
        float x = line.rtl() ? left + width - w : left;
        for (Run r : line.runs()) {
            cs.beginText();
            cs.setFont(r.font(), size);
            cs.newLineAtOffset(x, baseline);
            cs.showText(r.text());
            cs.endText();
            x += r.font().getStringWidth(r.text()) / 1000 * size;
        }
        return w;
    }

    /** 按给定的文字矩阵（可以旋转）画一行，各段依次排列。用于水印。 */
    public void show(PDPageContentStream cs, Line line, float size, org.apache.pdfbox.util.Matrix matrix) throws IOException {
        cs.beginText();
        cs.setTextMatrix(matrix);
        for (Run r : line.runs()) {
            cs.setFont(r.font(), size);
            cs.showText(r.text());
        }
        cs.endText();
    }

    /** 一段不断行的文字（页眉、水印）：整理为显示顺序的一行。 */
    public Line single(String text) {
        String t = text == null ? "" : text.replace('\n', ' ').replace('\t', ' ');
        return visualLine(shape(t), isRtl(t));
    }

    /** 段落方向：第一个强方向字符是阿拉伯文、希伯来文等时为从右到左。 */
    public static boolean isRtl(String text) {
        return Bidi.getBaseDirection(text) == Bidi.RTL;
    }

    /** 阿拉伯文连写（转换为表现形式）；没有阿拉伯字母时原样返回。 */
    public static String shape(String logical) {
        if (logical.chars().noneMatch(c -> c >= 0x0600 && c <= 0x06FF)) {
            return logical;
        }
        try {
            return SHAPER.shape(logical);
        } catch (ArabicShapingException e) {
            return logical;
        }
    }

    /** 一行逻辑顺序的文字 → 显示顺序（双向算法 + 镜像）。 */
    public static String reorder(String logical, boolean rtl) {
        if (logical.isEmpty()) {
            return logical;
        }
        Bidi bidi = new Bidi();
        bidi.setPara(logical, rtl ? Bidi.RTL : Bidi.LTR, null);
        return bidi.writeReordered(Bidi.DO_MIRRORING);
    }

    private Line visualLine(String logical, boolean rtl) {
        String visual = reorder(logical, rtl);
        List<Run> runs = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        PDFont curFont = null;
        float units = 0;
        for (int i = 0; i < visual.length(); ) {
            int cp = visual.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.getType(cp) == Character.FORMAT || Character.getType(cp) == Character.CONTROL) {
                continue; // 方向标记等不可见字符
            }
            int fi = fontFor(cp);
            String ch;
            PDFont f;
            if (fi < 0) {
                ch = Character.isWhitespace(cp) ? " " : "?";
                f = fonts.get(fontFor(ch.codePointAt(0)));
            } else {
                ch = new String(Character.toChars(cp));
                f = fonts.get(fi);
            }
            if (curFont != null && f != curFont) {
                runs.add(new Run(curFont, cur.toString()));
                cur.setLength(0);
            }
            curFont = f;
            cur.append(ch);
            units += width(ch.codePointAt(0));
        }
        if (curFont != null && cur.length() > 0) {
            runs.add(new Run(curFont, cur.toString()));
        }
        return new Line(List.copyOf(runs), units, rtl);
    }

    private int fontFor(int cp) {
        for (int i = 0; i < fonts.size(); i++) {
            Boolean ok = encodable.get(i).get(cp);
            if (ok == null) {
                ok = canEncode(fonts.get(i), cp);
                encodable.get(i).put(cp, ok);
            }
            if (ok) {
                return i;
            }
        }
        return -1;
    }

    private static boolean canEncode(PDFont font, int cp) {
        try {
            byte[] b = font.encode(new String(Character.toChars(cp)));
            if (font instanceof PDType0Font t0) {
                // 没有字形的字符会被编码为 0 号字形（.notdef）
                int gid = t0.codeToGID(t0.readCode(new java.io.ByteArrayInputStream(b)));
                return gid != 0 || Character.isWhitespace(cp);
            }
            return true;
        } catch (IOException | IllegalArgumentException | IllegalStateException e) {
            return false;
        }
    }

    private float width(int cp) {
        Float w = widths.get(cp);
        if (w == null) {
            int fi = fontFor(cp);
            String ch = fi < 0 ? (Character.isWhitespace(cp) ? " " : "?") : new String(Character.toChars(cp));
            PDFont f = fonts.get(fi < 0 ? fontFor(ch.codePointAt(0)) : fi);
            try {
                w = f.getStringWidth(ch);
            } catch (IOException | IllegalArgumentException e) {
                w = 500f;
            }
            widths.put(cp, w);
        }
        return w;
    }
}
