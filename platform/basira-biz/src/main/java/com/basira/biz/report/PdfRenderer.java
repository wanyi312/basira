package com.basira.biz.report;

import com.basira.sdk.doc.PdfText;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;

/**
 * 报告快照的 PDF（6.3）。字体按配置顺序回退（{@code biz.pdf-font-files}，如 Noto Sans SC、Noto Naskh Arabic）；
 * 阿拉伯文连写、从右到左排版（右对齐）由 {@link PdfText} 完成（待确认问题第 42 项）。未配置字体时只能显示 ASCII，其他字符显示为“?”。
 */
public class PdfRenderer {

    private static final float MARGIN = 50;
    private static final float WIDTH = PDRectangle.A4.getWidth() - 2 * MARGIN;

    private final List<String> fontFiles;

    public PdfRenderer(List<String> fontFiles) {
        this.fontFiles = List.copyOf(fontFiles);
    }

    /** @param blocks 依次排版的段落：{@code {"style": "title"|"heading"|"text"|"meta", "text": ...}} */
    public byte[] render(String classification, List<Map<String, String>> blocks) {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PdfText text = PdfText.load(doc, fontFiles);
            Writer w = new Writer(doc, text, classification == null ? "" : classification);
            for (Map<String, String> b : blocks) {
                String style = b.getOrDefault("style", "text");
                float size = switch (style) {
                    case "title" -> 18;
                    case "heading" -> 13;
                    case "meta" -> 8;
                    default -> 10.5f;
                };
                if (!style.equals("text") && !style.equals("meta")) {
                    w.gap(size * 0.6f);
                }
                for (String para : String.valueOf(b.getOrDefault("text", "")).split("\n")) {
                    for (PdfText.Line line : text.layout(para, size, WIDTH)) {
                        w.line(line, size);
                    }
                }
                w.gap(size * 0.4f);
            }
            w.close();
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("PDF rendering failed", e);
        }
    }

    private static final class Writer {
        private final PDDocument doc;
        private final PdfText text;
        private final String classification;
        private PDPageContentStream cs;
        private float y;
        private int pages;

        Writer(PDDocument doc, PdfText text, String classification) throws IOException {
            this.doc = doc;
            this.text = text;
            this.classification = classification;
            newPage();
        }

        private void newPage() throws IOException {
            if (cs != null) {
                cs.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            pages++;
            cs = new PDPageContentStream(doc, page);
            float top = page.getMediaBox().getHeight();
            // 页眉：密级；页脚：页码（居中）
            text.draw(cs, text.single(classification), 8, MARGIN, WIDTH, top - 30);
            PdfText.Line num = text.single(String.valueOf(pages));
            text.draw(cs, num, 8, MARGIN + (WIDTH - num.width(8)) / 2, num.width(8), 25);
            y = top - MARGIN - 10;
        }

        void line(PdfText.Line line, float size) throws IOException {
            if (y - size * 1.4f < MARGIN) {
                newPage();
            }
            y -= size * 1.4f;
            text.draw(cs, line, size, MARGIN, WIDTH, y);
        }

        void gap(float g) {
            y -= g;
        }

        void close() throws IOException {
            cs.close();
        }
    }
}
