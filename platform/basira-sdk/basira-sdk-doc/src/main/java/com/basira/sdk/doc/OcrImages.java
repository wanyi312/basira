package com.basira.sdk.doc;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;

/**
 * 交给 OCR 引擎的图片：扫描版 PDF 的页渲染成图片，上传的图片（JPEG、PNG、TIFF）统一转码。
 * 输出 JPEG，长边不超过 {@link #MAX_SIDE}、短边不小于 {@link #MIN_SIDE}，大小不超过 {@link #MAX_BYTES}
 * （常见 OCR 引擎的限制：单张 20–10000 像素、3 MB 以内）。
 */
public final class OcrImages {

    /** 渲染分辨率：扫描件文字 200 DPI 足够识别，再高只是增加体积。 */
    static final float DPI = 200f;
    static final int MAX_SIDE = 4000;
    static final int MIN_SIDE = 20;
    static final int MAX_BYTES = 2_900_000;
    /** 解码前检查的像素上限，防止“解压炸弹”图片耗尽内存。 */
    static final long MAX_PIXELS = 100_000_000L;

    private OcrImages() {
    }

    /** 一张待识别的图片：{@code page} 从 1 开始（单张图片为 1）。 */
    public record Image(int page, byte[] jpeg, int width, int height) {
    }

    /** 渲染 PDF 的指定页（从 1 开始，按给定顺序）。 */
    public static List<Image> pdfPages(byte[] pdf, List<Integer> pages) {
        try (PDDocument doc = Loader.loadPDF(pdf, "", null, null, IOUtils.createTempFileOnlyStreamCache())) {
            PDFRenderer renderer = new PDFRenderer(doc);
            List<Image> out = new ArrayList<>();
            for (int page : pages) {
                if (page < 1 || page > doc.getNumberOfPages()) {
                    continue;
                }
                var box = doc.getPage(page - 1).getCropBox();
                float longest = Math.max(box.getWidth(), box.getHeight()) / 72f * DPI;
                float dpi = longest > MAX_SIDE ? DPI * MAX_SIDE / longest : DPI;
                BufferedImage img = renderer.renderImageWithDPI(page - 1, dpi, ImageType.RGB);
                out.add(encode(page, img));
            }
            return out;
        } catch (InvalidPasswordException e) {
            throw new TextExtract.Failure(TextExtract.Failure.Kind.ENCRYPTED, "PDF is password protected", e);
        } catch (IOException e) {
            throw new TextExtract.Failure(TextExtract.Failure.Kind.CORRUPT, "Cannot render PDF: " + e.getMessage(), e);
        }
    }

    /** 一张内嵌图片（{@link TextExtract.EmbeddedImage#ref()}）转成的待识别图片。 */
    public record Embedded(String ref, Image image) {
    }

    /** Word 包中单张图片的大小上限。 */
    static final long MAX_MEDIA_BYTES = 20L * 1024 * 1024;

    /**
     * 按文本提取给出的引用取出文档中的内嵌图片（PDF 页内图片、Word 插入的图片），按给定顺序返回。
     * 取不出、格式不支持（如 EMF/WMF 矢量图）或像素太少的图片跳过，不影响其他图片。
     */
    public static List<Embedded> embedded(String mime, byte[] content, List<String> refs) {
        List<Embedded> out = new ArrayList<>();
        if (refs.isEmpty()) {
            return out;
        }
        if (TextExtract.PDF.equals(mime)) {
            try (PDDocument doc = Loader.loadPDF(content, "", null, null, IOUtils.createTempFileOnlyStreamCache())) {
                java.util.Map<Integer, List<PdfImages.Found>> pages = new java.util.HashMap<>();
                for (String ref : refs) {
                    String[] p = ref.split(":");
                    if (p.length != 3 || !"pdf".equals(p[0])) {
                        continue;
                    }
                    try {
                        int page = Integer.parseInt(p[1]);
                        int index = Integer.parseInt(p[2]);
                        if (page < 1 || page > doc.getNumberOfPages()) {
                            continue;
                        }
                        List<PdfImages.Found> found = pages.computeIfAbsent(page, k -> {
                            try {
                                return PdfImages.onPage(doc, k);
                            } catch (IOException e) {
                                return List.of();
                            }
                        });
                        if (index >= 0 && index < found.size()) {
                            out.add(new Embedded(ref, encode(page, found.get(index).image().getImage())));
                        }
                    } catch (IOException | RuntimeException e) {
                        // 跳过这张
                    }
                }
            } catch (IOException e) {
                throw new TextExtract.Failure(TextExtract.Failure.Kind.CORRUPT, "Cannot read PDF: " + e.getMessage(), e);
            }
            return out;
        }
        if (TextExtract.DOCX.equals(mime)) {
            java.util.Map<String, byte[]> media = new java.util.HashMap<>();
            java.util.Set<String> wanted = new java.util.HashSet<>();
            refs.forEach(r -> {
                if (r.startsWith("docx:")) {
                    wanted.add(r.substring(5));
                }
            });
            try (java.util.zip.ZipInputStream zip = new java.util.zip.ZipInputStream(new ByteArrayInputStream(content))) {
                java.util.zip.ZipEntry e;
                while ((e = zip.getNextEntry()) != null && media.size() < wanted.size()) {
                    if (wanted.contains(e.getName())) {
                        byte[] b = zip.readNBytes((int) MAX_MEDIA_BYTES + 1);
                        if (b.length <= MAX_MEDIA_BYTES) {
                            media.put(e.getName(), b);
                        }
                    }
                }
            } catch (IOException e) {
                throw new TextExtract.Failure(TextExtract.Failure.Kind.CORRUPT, "Cannot read Word document: " + e.getMessage(), e);
            }
            for (String ref : refs) {
                byte[] b = ref.startsWith("docx:") ? media.get(ref.substring(5)) : null;
                if (b == null) {
                    continue;
                }
                try {
                    Image img = picture(b);
                    if (img.width() >= PdfImages.MIN_PIXEL_SIDE && img.height() >= PdfImages.MIN_PIXEL_SIDE
                            && (long) img.width() * img.height() >= PdfImages.MIN_PIXELS) {
                        out.add(new Embedded(ref, img));
                    }
                } catch (TextExtract.Failure f) {
                    // 格式不支持或损坏：跳过
                }
            }
        }
        return out;
    }

    /** 上传的图片：解码后按限制缩放、转成 JPEG。 */
    public static Image picture(byte[] content) {
        BufferedImage img;
        try (var in = ImageIO.createImageInputStream(new ByteArrayInputStream(content))) {
            var readers = in == null ? null : ImageIO.getImageReaders(in);
            if (readers == null || !readers.hasNext()) {
                throw new TextExtract.Failure(TextExtract.Failure.Kind.UNSUPPORTED, "Unsupported image format", null);
            }
            var reader = readers.next();
            try {
                reader.setInput(in, true, true);
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels > MAX_PIXELS) {
                    throw new TextExtract.Failure(TextExtract.Failure.Kind.TOO_LARGE, "Image has too many pixels: " + pixels, null);
                }
                img = reader.read(0);
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            if (e instanceof TextExtract.Failure f) {
                throw f;
            }
            throw new TextExtract.Failure(TextExtract.Failure.Kind.CORRUPT, "Cannot read image: " + e.getMessage(), e);
        }
        return encode(1, img);
    }

    static Image encode(int page, BufferedImage src) {
        BufferedImage img = scale(rgb(src), MAX_SIDE);
        if (Math.min(img.getWidth(), img.getHeight()) < MIN_SIDE) {
            throw new TextExtract.Failure(TextExtract.Failure.Kind.UNSUPPORTED, "Image is too small to read", null);
        }
        float quality = 0.85f;
        byte[] out = jpeg(img, quality);
        // 太大：先降质量，再缩小
        while (out.length > MAX_BYTES) {
            if (quality > 0.55f) {
                quality -= 0.15f;
            } else {
                img = scale(img, (int) (Math.max(img.getWidth(), img.getHeight()) * 0.8));
            }
            out = jpeg(img, quality);
        }
        return new Image(page, out, img.getWidth(), img.getHeight());
    }

    private static BufferedImage rgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) {
            return src;
        }
        // 透明背景（PNG）铺白底，灰度、调色板图转成 RGB
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, out.getWidth(), out.getHeight());
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return out;
    }

    private static BufferedImage scale(BufferedImage src, int maxSide) {
        int longest = Math.max(src.getWidth(), src.getHeight());
        if (longest <= maxSide) {
            return src;
        }
        double f = (double) maxSide / longest;
        int w = Math.max(1, (int) Math.round(src.getWidth() * f));
        int h = Math.max(1, (int) Math.round(src.getHeight() * f));
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, w, h, null);
        g.dispose();
        return out;
    }

    private static byte[] jpeg(BufferedImage img, float quality) {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(); ImageOutputStream out = ImageIO.createImageOutputStream(bytes)) {
            writer.setOutput(out);
            ImageWriteParam param = writer.getDefaultWriteParam();
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(quality);
            writer.write(null, new IIOImage(img, null, null), param);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("JPEG encoding failed", e);
        } finally {
            writer.dispose();
        }
    }
}
