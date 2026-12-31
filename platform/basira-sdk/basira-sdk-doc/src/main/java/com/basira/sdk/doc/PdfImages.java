package com.basira.sdk.doc;

import java.io.IOException;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import org.apache.pdfbox.contentstream.PDFStreamEngine;
import org.apache.pdfbox.contentstream.operator.DrawObject;
import org.apache.pdfbox.contentstream.operator.Operator;
import org.apache.pdfbox.contentstream.operator.state.Concatenate;
import org.apache.pdfbox.contentstream.operator.state.Restore;
import org.apache.pdfbox.contentstream.operator.state.Save;
import org.apache.pdfbox.contentstream.operator.state.SetGraphicsStateParameters;
import org.apache.pdfbox.contentstream.operator.state.SetMatrix;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.util.Matrix;

/**
 * 有文字层的 PDF 页中画出的图片（图表、截图、插图），交给文字识别。过滤掉不值得识别的：
 * <ul>
 *   <li>显示得很小（任一边小于 {@link #MIN_SHOWN_SIDE} 磅，或面积不到本页的 {@link #MIN_SHOWN_SHARE}）：logo、图标、装饰；</li>
 *   <li>铺满整页（超过本页面积的 {@link #MAX_SHOWN_SHARE}）：背景、已带文字层的扫描图（重复识别只会产生重复内容）；</li>
 *   <li>像素太少（{@link #MIN_PIXEL_SIDE}、{@link #MIN_PIXELS}）：识别不出文字；</li>
 *   <li>同一张图出现在多页：页眉 logo、水印（在 {@link TextExtract} 中按全部有文字的页判断）。</li>
 * </ul>
 * 编号 {@code index} 是该页中尺寸合格的图片按绘制顺序的序号（不受多页去重影响），识别时据此重新找到同一张图。
 */
final class PdfImages extends PDFStreamEngine {

    static final float MIN_SHOWN_SIDE = 50f;
    static final float MIN_SHOWN_SHARE = 0.02f;
    static final float MAX_SHOWN_SHARE = 0.8f;
    static final int MIN_PIXEL_SIDE = 40;
    static final int MIN_PIXELS = 40_000;
    /** 嵌套表单的层数上限（防止恶意文档循环引用）。 */
    private static final int MAX_FORM_DEPTH = 8;

    /** 一张合格的图片。{@code key} 为图片对象本身（同一对象出现在多页时相同）。 */
    record Found(int page, int index, PDImageXObject image, COSBase key) {
    }

    private final List<PDImageXObject> drawn = new ArrayList<>();
    private final Map<COSBase, Boolean> seen = new IdentityHashMap<>();
    private float pageArea;
    private int formDepth;

    private PdfImages() {
        addOperator(new Concatenate(this));
        addOperator(new DrawObject(this));
        addOperator(new SetGraphicsStateParameters(this));
        addOperator(new Save(this));
        addOperator(new Restore(this));
        addOperator(new SetMatrix(this));
    }

    /** 一页中尺寸合格的图片（同一页重复绘制的同一张图只算一次）。 */
    static List<Found> onPage(PDDocument doc, int page) throws IOException {
        PdfImages e = new PdfImages();
        PDPage p = doc.getPage(page - 1);
        e.pageArea = Math.max(1f, p.getCropBox().getWidth() * p.getCropBox().getHeight());
        e.processPage(p);
        List<Found> out = new ArrayList<>();
        for (PDImageXObject img : e.drawn) {
            out.add(new Found(page, out.size(), img, img.getCOSObject()));
        }
        return out;
    }

    @Override
    protected void processOperator(Operator operator, List<COSBase> operands) throws IOException {
        if (!"Do".equals(operator.getName()) || operands.isEmpty() || !(operands.get(0) instanceof COSName name)) {
            super.processOperator(operator, operands);
            return;
        }
        PDXObject x = getResources() == null ? null : getResources().getXObject(name);
        if (x instanceof PDImageXObject img) {
            Matrix ctm = getGraphicsState().getCurrentTransformationMatrix();
            float w = Math.abs(ctm.getScalingFactorX());
            float h = Math.abs(ctm.getScalingFactorY());
            float share = w * h / pageArea;
            boolean shown = w >= MIN_SHOWN_SIDE && h >= MIN_SHOWN_SIDE && share >= MIN_SHOWN_SHARE && share <= MAX_SHOWN_SHARE;
            boolean pixels = img.getWidth() >= MIN_PIXEL_SIDE && img.getHeight() >= MIN_PIXEL_SIDE
                    && (long) img.getWidth() * img.getHeight() >= MIN_PIXELS;
            if (shown && pixels && seen.put(img.getCOSObject(), Boolean.TRUE) == null) {
                drawn.add(img);
            }
        } else if (x instanceof PDFormXObject form && formDepth < MAX_FORM_DEPTH) {
            formDepth++;
            try {
                showForm(form);
            } finally {
                formDepth--;
            }
        }
    }
}
