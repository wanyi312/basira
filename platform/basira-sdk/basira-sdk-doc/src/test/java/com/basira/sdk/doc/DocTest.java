package com.basira.sdk.doc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

class DocTest {

    /** macOS 自带、包含中文和阿拉伯文表现形式的字体；其他环境跳过需要字体的测试。 */
    static final String FONT = "/System/Library/Fonts/Supplemental/Arial Unicode.ttf";

    @Test
    void arabicLettersAreJoinedIntoPresentationForms() {
        // س ل ا م：sin 首形 FEB3、lam-alef 连字 FEFC（尾形）、mim 独立形 FEE1
        String shaped = PdfText.shape("سلام");
        assertThat(shaped).isEqualTo("ﺳﻼﻡ");
        assertThat(PdfText.shape("Basira 报告")).isEqualTo("Basira 报告");
    }

    @Test
    void linesAreReorderedForDisplay() {
        assertThat(PdfText.isRtl("مرحبا world")).isTrue();
        assertThat(PdfText.isRtl("hello مرحبا")).isFalse();
        assertThat(PdfText.isRtl("2026 تقرير")).isTrue(); // 数字不是强方向字符
        // 从左到右的段落中嵌入阿拉伯文：阿拉伯文部分倒序
        assertThat(PdfText.reorder("ab اب", false)).isEqualTo("ab با");
        // 从右到左的段落：整体倒序，括号镜像，数字保持从左到右
        assertThat(PdfText.reorder("ا (12)", true)).isEqualTo("(12) ا");
    }

    @Test
    void withoutFontsUnsupportedCharactersBecomeQuestionMarks() {
        try (PDDocument doc = new PDDocument()) {
            PdfText t = PdfText.load(doc, List.of("", "/no/such/font.ttf"));
            PdfText.Line line = t.single("A 报告");
            assertThat(String.join("", line.runs().stream().map(PdfText.Run::text).toList())).isEqualTo("A ??");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    @Test
    void mixedChineseArabicAndLatinRenderWithRightAlignment() throws Exception {
        assumeTrue(new File(FONT).isFile(), "test font not available");
        byte[] pdf;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PdfText t = PdfText.load(doc, PdfText.split(FONT + ", /no/such.ttf"));
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                float y = 700;
                for (String para : List.of("中文报告 Basira", "تقرير عن السفينة البحرية في الخليج العربي مع تفاصيل كثيرة ومهمة جدا للمحللين",
                        "Mixed: السفينة 123")) {
                    for (PdfText.Line l : t.layout(para, 12, 200)) {
                        assertThat(l.width(12)).isLessThanOrEqualTo(200.5f);
                        t.draw(cs, l, 12, 50, 200, y);
                        y -= 16;
                    }
                }
            }
            List<PdfText.Line> arabic = t.layout("تقرير عن السفينة البحرية في الخليج العربي مع تفاصيل كثيرة ومهمة جدا للمحللين", 12, 200);
            assertThat(arabic).hasSizeGreaterThan(1);
            assertThat(arabic).allMatch(PdfText.Line::rtl);
            // 显示顺序：第一行的最右边是段落的第一个词“تقرير”（连写形式）
            String first = String.join("", arabic.get(0).runs().stream().map(PdfText.Run::text).toList());
            assertThat(first).endsWith(new StringBuilder(PdfText.shape("تقرير")).reverse().toString());
            assertThat(first).doesNotContain("?");
            doc.save(out);
            pdf = out.toByteArray();
        }
        try (PDDocument read = Loader.loadPDF(pdf)) {
            assertThat(new PDFTextStripper().getText(read)).contains("中文报告", "Basira", "123");
        }
    }

    @Test
    void docxIsAValidPackageWithRightToLeftParagraphs() throws Exception {
        byte[] docx = Docx.build("INTERNAL", "Report <1>", List.of(
                Map.of("style", "title", "text", "报告 & 摘要"),
                Map.of("style", "heading", "text", "الملخص"),
                Map.of("style", "text", "text", "first line\nسطر ثان\u0001")),
                Docx.Fonts.DEFAULT, Instant.parse("2026-12-16T01:02:03.456Z"));
        Map<String, String> parts = new HashMap<>();
        try (ZipInputStream zip = new ZipInputStream(new ByteArrayInputStream(docx))) {
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                parts.put(e.getName(), new String(zip.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(parts).containsKeys("[Content_Types].xml", "_rels/.rels", "word/document.xml", "word/styles.xml",
                "word/header1.xml", "word/footer1.xml", "word/_rels/document.xml.rels", "docProps/core.xml");
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        for (var e : parts.entrySet()) {
            f.newDocumentBuilder().parse(new ByteArrayInputStream(e.getValue().getBytes(StandardCharsets.UTF_8)));
        }
        String doc = parts.get("word/document.xml");
        assertThat(doc).contains("报告 &amp; 摘要", "<w:pStyle w:val=\"Title\"/></w:pPr>");
        assertThat(doc).contains("<w:pStyle w:val=\"Heading1\"/><w:bidi/></w:pPr><w:r><w:rPr><w:rtl/></w:rPr>");
        assertThat(doc).contains("<w:pStyle w:val=\"Normal\"/><w:bidi/>").doesNotContain("\u0001");
        assertThat(parts.get("word/header1.xml")).contains("INTERNAL");
        assertThat(parts.get("word/styles.xml")).contains("w:cs=\"Noto Naskh Arabic\"", "w:eastAsia=\"Noto Sans SC\"");
        assertThat(parts.get("docProps/core.xml")).contains("Report &lt;1&gt;", "2026-12-16T01:02:03Z");
    }

    @Test
    void wordTextIsExtractedPerParagraph() {
        byte[] docx = Docx.build("INTERNAL", "T", List.of(
                Map.of("style", "title", "text", "报告 & 摘要"),
                Map.of("style", "heading", "text", "الملخص"),
                Map.of("style", "text", "text", "first line\nسطر ثان")),
                Docx.Fonts.DEFAULT, Instant.parse("2026-12-16T00:00:00Z"));
        TextExtract.Result r = TextExtract.extract(TextExtract.DOCX, docx);
        assertThat(r.parts()).extracting(TextExtract.Part::text).containsExactly("报告 & 摘要", "الملخص", "first line", "سطر ثان");
        assertThat(r.truncated()).isFalse();
    }

    @Test
    void wordWithExternalEntitiesIsRejectedWithoutResolvingThem() throws Exception {
        String xml = "<?xml version=\"1.0\"?><!DOCTYPE d [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body><w:p><w:r><w:t>&x;</w:t>"
                + "</w:r></w:p></w:body></w:document>";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(xml.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        try {
            TextExtract.Result r = TextExtract.docx(out.toByteArray());
            assertThat(r.text()).doesNotContain("root:");
        } catch (TextExtract.Failure e) {
            assertThat(e.kind()).isEqualTo(TextExtract.Failure.Kind.CORRUPT);
        }
    }

    @Test
    void pdfTextIsExtractedPerPageWithArabicInLogicalOrder() throws Exception {
        assumeTrue(new File(FONT).isFile(), "test font not available");
        byte[] pdf;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            PdfText t = PdfText.load(doc, List.of(FONT));
            for (String para : List.of("Page one 中文", "السفينة في الميناء")) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    for (PdfText.Line l : t.layout(para, 14, 400)) {
                        t.draw(cs, l, 14, 50, 400, 700);
                    }
                }
            }
            doc.addPage(new PDPage());               // 空白页（扫描件同样没有文本层）
            doc.save(out);
            pdf = out.toByteArray();
        }
        TextExtract.Result r = TextExtract.extract(TextExtract.PDF, pdf);
        assertThat(r.pages()).isEqualTo(3);
        assertThat(r.parts()).extracting(TextExtract.Part::page).containsExactly(1, 2);
        assertThat(r.parts().get(0).text()).isEqualTo("Page one 中文");
        // 连写形式经 NFKC 还原为基本字母，词序为阅读顺序
        assertThat(r.parts().get(1).text()).isEqualTo("السفينة في الميناء");
    }

    @Test
    void pageLinesAreReflowedIntoParagraphs() {
        // 中文：PDFBox 把每行都当成一段（不采用）；标题、段落末行较短，另起一段；折行的两个汉字之间不加空格
        String zh = String.join(TextExtract.PARAGRAPH, "第一页：远洋渔船异常动态简报\n",
                "12月18日，渔船“海鹰号”在南海北部海域关闭船舶自动识别系统约八小时。该船由华澜\n",
                "远洋渔业公司运营，母港为湛江港。\n",
                "海事监测中心分析员陈立明指出，“海鹰号”在关闭识别系统期间与冷藏运输船“北辰号”\n", "在公海会合。\n");
        assertThat(TextExtract.reflow(zh)).isEqualTo("第一页：远洋渔船异常动态简报\n\n"
                + "12月18日，渔船“海鹰号”在南海北部海域关闭船舶自动识别系统约八小时。该船由华澜远洋渔业公司运营，母港为湛江港。\n\n"
                + "海事监测中心分析员陈立明指出，“海鹰号”在关闭识别系统期间与冷藏运输船“北辰号”在公海会合。");
        // 英文：采用 PDFBox 的段落；段内折行加空格，短标题另起一段
        String en = "Air Activity Note\nOn 19 December, a transport aircraft registered to Northwind Air Logistics landed at Salalah\n"
                + "Airport after a flight from Djibouti. Northwind Air Logistics is part of Meridian Holdings Group.\n" + TextExtract.PARAGRAPH
                + "The flight crew coordinated with ground staff of Falcon Ground Services before the aircraft\n"
                + "departed for Muscat the next morning.\n" + TextExtract.PARAGRAPH;
        assertThat(TextExtract.reflow(en)).isEqualTo("Air Activity Note\n\n"
                + "On 19 December, a transport aircraft registered to Northwind Air Logistics landed at Salalah Airport after a flight "
                + "from Djibouti. Northwind Air Logistics is part of Meridian Holdings Group.\n\n"
                + "The flight crew coordinated with ground staff of Falcon Ground Services before the aircraft departed for Muscat the next morning.");
        assertThat(TextExtract.joinLines(List.of("该船由华潮远洋渔业公司运营，", "母港为湛江港。"))).isEqualTo("该船由华潮远洋渔业公司运营，母港为湛江港。");
        assertThat(TextExtract.joinLines(List.of("after a flight", " from Djibouti.", ""))).isEqualTo("after a flight from Djibouti.");
        // 短行组成的列表、表格不合并
        assertThat(TextExtract.reflow("Name: A\nPort: B\nFlag: C")).isEqualTo("Name: A\n\nPort: B\n\nFlag: C");
        // 中文全角标点保持原样；阿拉伯文连写形式、拉丁连字还原
        assertThat(TextExtract.normalize("第一页：简报，12月18日")).isEqualTo("第一页：简报，12月18日");
        assertThat(TextExtract.normalize("\uFB01le \uFEE1")).isEqualTo("file \u0645");
    }

    @Test
    void scannedPagesAreRenderedAndPicturesNormalizedForOcr() throws Exception {
        byte[] pdf;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            doc.addPage(new PDPage());
            doc.save(out);
            pdf = out.toByteArray();
        }
        TextExtract.Result r = TextExtract.extract(TextExtract.PDF, pdf);
        assertThat(r.parts()).isEmpty();
        assertThat(r.pagesWithoutText()).containsExactly(1, 2);
        List<OcrImages.Image> pages = OcrImages.pdfPages(pdf, List.of(2, 9));
        assertThat(pages).extracting(OcrImages.Image::page).containsExactly(2); // 不存在的页忽略
        assertThat(pages.get(0).width()).isBetween(1699, 1700); // US Letter 8.5 英寸 × 200 DPI（渲染取整）
        assertThat(pages.get(0).jpeg()).startsWith((byte) 0xFF, (byte) 0xD8);

        // 透明 PNG、超长边的图片：转成 JPEG 并缩小到 4000 像素以内
        java.awt.image.BufferedImage big = new java.awt.image.BufferedImage(6000, 300, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(big, "png", png);
        OcrImages.Image pic = OcrImages.picture(png.toByteArray());
        assertThat(pic.width()).isEqualTo(4000);
        assertThat(pic.height()).isEqualTo(200);
        assertThat(pic.jpeg().length).isLessThanOrEqualTo(OcrImages.MAX_BYTES);
        assertThat(kind(() -> OcrImages.picture("not an image".getBytes(StandardCharsets.UTF_8))))
                .isEqualTo(TextExtract.Failure.Kind.UNSUPPORTED);
    }

    @Test
    void wordImagesAreFoundInPlaceAndSmallOrUnreadableOnesSkipped() throws Exception {
        String w = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
        String rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
        String doc = "<w:document xmlns:w=\"" + w + "\" xmlns:r=\"" + rel + "\" xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">"
                + "<w:body><w:p><w:r><w:t>第一段</w:t></w:r></w:p>"
                + "<w:p><w:r><w:drawing><a:blip r:embed=\"rId7\"/></w:drawing></w:r></w:p>"         // 单独一段的图片
                + "<w:p><w:r><w:t>第二段</w:t></w:r><w:r><w:drawing><a:blip r:embed=\"rId8\"/></w:drawing></w:r></w:p>"
                + "<w:p><w:r><w:drawing><a:blip r:embed=\"rId7\"/></w:drawing></w:r></w:p>"         // 同一张图再次出现：只算一次
                + "<w:p><w:r><w:drawing><a:blip r:embed=\"rId9\"/></w:drawing></w:r></w:p>"         // EMF：识别时跳过
                + "<w:p><w:r><w:drawing><a:blip r:embed=\"rId10\"/></w:drawing></w:r></w:p>"        // 外部链接：不算
                + "</w:body></w:document>";
        String rels = "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId7\" Type=\"" + rel + "/image\" Target=\"media/image1.png\"/>"
                + "<Relationship Id=\"rId8\" Type=\"" + rel + "/image\" Target=\"media/logo.png\"/>"
                + "<Relationship Id=\"rId9\" Type=\"" + rel + "/image\" Target=\"media/image3.emf\"/>"
                + "<Relationship Id=\"rId10\" Type=\"" + rel + "/image\" Target=\"http://example.org/x.png\" TargetMode=\"External\"/>"
                + "</Relationships>";
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(bytes)) {
            for (var e : Map.of("word/document.xml", doc.getBytes(StandardCharsets.UTF_8),
                    "word/_rels/document.xml.rels", rels.getBytes(StandardCharsets.UTF_8),
                    "word/media/image1.png", png(600, 300), "word/media/logo.png", png(90, 30),
                    "word/media/image3.emf", new byte[] {1, 0, 0, 0, 108, 0, 0, 0}).entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(e.getKey()));
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
        TextExtract.Result r = TextExtract.extract(TextExtract.DOCX, bytes.toByteArray());
        assertThat(r.parts()).extracting(TextExtract.Part::text).containsExactly("第一段", "第二段");
        assertThat(r.images()).extracting(i -> i.ref() + "@" + i.afterPart()).containsExactly(
                "docx:word/media/image1.png@1", "docx:word/media/logo.png@2", "docx:word/media/image3.emf@2");
        List<OcrImages.Embedded> got = OcrImages.embedded(TextExtract.DOCX, bytes.toByteArray(),
                r.images().stream().map(TextExtract.EmbeddedImage::ref).toList());
        // logo 像素太少、EMF 解码不了：都跳过
        assertThat(got).extracting(OcrImages.Embedded::ref).containsExactly("docx:word/media/image1.png");
        assertThat(got.get(0).image().jpeg()).startsWith((byte) 0xFF, (byte) 0xD8);
    }

    @Test
    void pdfImagesOnTextPagesAreFilteredLikeAnAnalystWould() throws Exception {
        byte[] pdf;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var font = new org.apache.pdfbox.pdmodel.font.PDType1Font(org.apache.pdfbox.pdmodel.font.Standard14Fonts.FontName.HELVETICA);
            var chart = org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc, image(800, 500));
            var logo = org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc, image(400, 200));
            var background = org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc, image(1700, 2200));
            var tiny = org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(doc, image(500, 500));
            for (int i = 1; i <= 2; i++) {
                PDPage page = new PDPage();
                doc.addPage(page);
                try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                    if (i == 2) {
                        cs.drawImage(background, 0, 0, 612, 792);   // 铺满整页
                    }
                    cs.beginText();
                    cs.setFont(font, 12);
                    cs.newLineAtOffset(50, 740);
                    cs.showText("Page " + i + " text");
                    cs.endText();
                    cs.drawImage(logo, 40, 730, 200, 60);          // 两页都有的页眉 logo（尺寸合格，按跨页去掉）
                    if (i == 1) {
                        cs.drawImage(chart, 50, 300, 400, 250);    // 图表
                        cs.drawImage(tiny, 500, 100, 20, 20);      // 显示得很小
                    }
                }
            }
            doc.save(out);
            pdf = out.toByteArray();
        }
        TextExtract.Result r = TextExtract.extract(TextExtract.PDF, pdf);
        assertThat(r.parts()).hasSize(2);
        assertThat(r.images()).extracting(i -> i.ref() + "@" + i.page() + "/" + i.afterPart()).containsExactly("pdf:1:1@1/1");
        List<OcrImages.Embedded> got = OcrImages.embedded(TextExtract.PDF, pdf, List.of("pdf:1:1", "pdf:1:9", "pdf:7:0"));
        assertThat(got).extracting(OcrImages.Embedded::ref).containsExactly("pdf:1:1");
        assertThat(got.get(0).image().width()).isEqualTo(800);
    }

    private static java.awt.image.BufferedImage image(int w, int h) {
        java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.awt.Graphics2D g = img.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setColor(java.awt.Color.BLACK);
        g.drawString("TEXT", 10, 20);
        g.dispose();
        return img;
    }

    private static byte[] png(int w, int h) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image(w, h), "png", out);
        return out.toByteArray();
    }

    @Test
    void brokenAndEncryptedPdfsAreReported() throws Exception {
        assertThat(kind(() -> TextExtract.pdf("not a pdf".getBytes(StandardCharsets.UTF_8)))).isEqualTo(TextExtract.Failure.Kind.CORRUPT);
        byte[] locked;
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            doc.addPage(new PDPage());
            var policy = new org.apache.pdfbox.pdmodel.encryption.StandardProtectionPolicy("owner", "user",
                    new org.apache.pdfbox.pdmodel.encryption.AccessPermission());
            policy.setEncryptionKeyLength(128);
            doc.protect(policy);
            doc.save(out);
            locked = out.toByteArray();
        }
        assertThat(kind(() -> TextExtract.pdf(locked))).isEqualTo(TextExtract.Failure.Kind.ENCRYPTED);
        assertThat(kind(() -> TextExtract.extract("application/msword", new byte[1]))).isEqualTo(TextExtract.Failure.Kind.UNSUPPORTED);
    }

    private static TextExtract.Failure.Kind kind(Runnable r) {
        try {
            r.run();
        } catch (TextExtract.Failure e) {
            return e.kind();
        }
        return null;
    }
}
