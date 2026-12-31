package com.basira.ntf.grant;

import com.basira.sdk.doc.PdfText;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.List;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.util.Matrix;

/**
 * 给跨组织交付的 PDF 每页叠加半透明、倾斜、平铺的水印（《通知交付服务详细设计》5.2）。
 * 配置了字体文件（逗号分隔，按顺序回退，如 Noto Sans SC、Noto Naskh Arabic）时写含姓名的完整文字，阿拉伯文姓名连写、按从右到左排序；
 * 没有配置时只写 ASCII 字段（工号、组织、时间）。
 */
public class Watermarker {

    private final List<String> fontFiles;

    public Watermarker(String fontFiles) {
        this.fontFiles = PdfText.split(fontFiles);
        for (String f : this.fontFiles) {
            if (!new File(f).canRead()) {
                throw new IllegalStateException("Watermark font not readable: " + f);
            }
        }
    }

    public boolean supportsNames() {
        return !fontFiles.isEmpty();
    }

    /** @param fullText 含姓名的水印；asciiText 不含姓名、只有 ASCII 字符，没有字体时使用 */
    public byte[] apply(byte[] pdf, String fullText, String asciiText) {
        try (PDDocument doc = Loader.loadPDF(pdf)) {
            PdfText text = PdfText.load(doc, fontFiles);
            PdfText.Line line = text.single(supportsNames() ? fullText : asciiText);
            PDExtendedGraphicsState gs = new PDExtendedGraphicsState();
            gs.setNonStrokingAlphaConstant(0.18f);
            float size = 14;
            float width = line.width(size);
            for (PDPage page : doc.getPages()) {
                PDRectangle box = page.getMediaBox();
                try (PDPageContentStream cs = new PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND,
                        true, true)) {
                    cs.setGraphicsStateParameters(gs);
                    cs.setNonStrokingColor(0.4f, 0.4f, 0.4f);
                    for (float y = -box.getHeight(); y < box.getHeight() * 1.5f; y += 120) {
                        for (float x = -box.getWidth(); x < box.getWidth() * 1.5f; x += width + 60) {
                            text.show(cs, line, size, Matrix.getRotateInstance(Math.toRadians(30), x, y));
                        }
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot watermark PDF", e);
        }
    }
}
