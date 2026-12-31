package com.basira.sdk.doc;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * 生成 Word 文档（.docx，Office Open XML）。不依赖 Apache POI：一个 docx 是几个 XML 文件组成的压缩包。
 * <ul>
 *   <li>段落样式：{@code title}、{@code heading}、{@code text}、{@code meta}（与 PDF 的段落一致）。</li>
 *   <li>从右到左的段落（第一个强方向字符是阿拉伯文等）设置 {@code w:bidi} 和 {@code w:rtl}；阿拉伯文的连写由 Word 完成。</li>
 *   <li>字体：西文、中文（eastAsia）、阿拉伯文（cs，复杂文种）分别指定，读者电脑上没有时 Word 自动替换。</li>
 *   <li>页眉写密级，页脚写页码。</li>
 * </ul>
 */
public final class Docx {

    /** 字体名（不是文件）：西文、中文、阿拉伯文。 */
    public record Fonts(String latin, String eastAsia, String complex) {
        public static final Fonts DEFAULT = new Fonts("Noto Sans", "Noto Sans SC", "Noto Naskh Arabic");
    }

    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";

    private Docx() {
    }

    /**
     * @param classification 密级（页眉）
     * @param title          文档属性中的标题
     * @param blocks         段落：{@code {"style": ..., "text": ...}}，文本中的换行分成多个段落
     */
    public static byte[] build(String classification, String title, List<Map<String, String>> blocks, Fonts fonts, Instant created) {
        StringBuilder body = new StringBuilder();
        for (Map<String, String> b : blocks) {
            String style = b.getOrDefault("style", "text");
            String styleId = switch (style) {
                case "title" -> "Title";
                case "heading" -> "Heading1";
                case "meta" -> "Meta";
                default -> "Normal";
            };
            for (String para : String.valueOf(b.getOrDefault("text", "")).split("\n", -1)) {
                body.append(paragraph(styleId, para));
            }
        }
        String document = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:document xmlns:w="%s" xmlns:r="%s"><w:body>%s<w:sectPr>\
                <w:headerReference w:type="default" r:id="rIdHeader"/><w:footerReference w:type="default" r:id="rIdFooter"/>\
                <w:pgSz w:w="11906" w:h="16838"/>\
                <w:pgMar w:top="1440" w:right="1134" w:bottom="1440" w:left="1134" w:header="567" w:footer="567" w:gutter="0"/>\
                </w:sectPr></w:body></w:document>""".formatted(W, R, body);
        String header = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:hdr xmlns:w="%s">%s</w:hdr>""".formatted(W, paragraph("Meta", classification == null ? "" : classification));
        String footer = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:ftr xmlns:w="%s"><w:p><w:pPr><w:pStyle w:val="Meta"/><w:jc w:val="center"/></w:pPr>\
                <w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText xml:space="preserve"> PAGE </w:instrText></w:r>\
                <w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>1</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r>\
                </w:p></w:ftr>""".formatted(W);
        String rFonts = "<w:rFonts w:ascii=\"%1$s\" w:hAnsi=\"%1$s\" w:eastAsia=\"%2$s\" w:cs=\"%3$s\"/>"
                .formatted(attr(fonts.latin()), attr(fonts.eastAsia()), attr(fonts.complex()));
        String styles = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <w:styles xmlns:w="%1$s">\
                <w:docDefaults><w:rPrDefault><w:rPr>%2$s<w:sz w:val="21"/><w:szCs w:val="21"/>\
                <w:lang w:val="en-US" w:eastAsia="zh-CN" w:bidi="ar-SA"/></w:rPr></w:rPrDefault>\
                <w:pPrDefault><w:pPr><w:spacing w:after="120" w:line="300" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults>\
                <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>\
                <w:style w:type="paragraph" w:styleId="Title"><w:name w:val="Title"/><w:basedOn w:val="Normal"/>\
                <w:pPr><w:spacing w:after="240"/></w:pPr><w:rPr><w:b/><w:bCs/><w:sz w:val="36"/><w:szCs w:val="36"/></w:rPr></w:style>\
                <w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/>\
                <w:pPr><w:keepNext/><w:spacing w:before="240" w:after="120"/><w:outlineLvl w:val="0"/></w:pPr>\
                <w:rPr><w:b/><w:bCs/><w:sz w:val="26"/><w:szCs w:val="26"/></w:rPr></w:style>\
                <w:style w:type="paragraph" w:styleId="Meta"><w:name w:val="Meta"/><w:basedOn w:val="Normal"/>\
                <w:rPr><w:color w:val="666666"/><w:sz w:val="16"/><w:szCs w:val="16"/></w:rPr></w:style>\
                </w:styles>""".formatted(W, rFonts);
        String contentTypes = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">\
                <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>\
                <Default Extension="xml" ContentType="application/xml"/>\
                <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>\
                <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>\
                <Override PartName="/word/header1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.header+xml"/>\
                <Override PartName="/word/footer1.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.footer+xml"/>\
                <Override PartName="/docProps/core.xml" ContentType="application/vnd.openxmlformats-package.core-properties+xml"/>\
                </Types>""";
        String rootRels = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">\
                <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>\
                <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>\
                </Relationships>""";
        String docRels = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">\
                <Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>\
                <Relationship Id="rIdHeader" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/header" Target="header1.xml"/>\
                <Relationship Id="rIdFooter" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/footer" Target="footer1.xml"/>\
                </Relationships>""";
        String core = """
                <?xml version="1.0" encoding="UTF-8" standalone="yes"?>
                <cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties" \
                xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:dcterms="http://purl.org/dc/terms/" \
                xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance"><dc:title>%s</dc:title><dc:creator>Basira</dc:creator>\
                <dcterms:created xsi:type="dcterms:W3CDTF">%s</dcterms:created></cp:coreProperties>""".formatted(
                text(title == null ? "" : title), created.truncatedTo(java.time.temporal.ChronoUnit.SECONDS));

        try (ByteArrayOutputStream out = new ByteArrayOutputStream(); ZipOutputStream zip = new ZipOutputStream(out)) {
            put(zip, "[Content_Types].xml", contentTypes);
            put(zip, "_rels/.rels", rootRels);
            put(zip, "docProps/core.xml", core);
            put(zip, "word/document.xml", document);
            put(zip, "word/styles.xml", styles);
            put(zip, "word/header1.xml", header);
            put(zip, "word/footer1.xml", footer);
            put(zip, "word/_rels/document.xml.rels", docRels);
            zip.finish();
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("DOCX generation failed", e);
        }
    }

    /** 一个段落；从右到左的段落设置段落方向和文字方向。 */
    static String paragraph(String styleId, String text) {
        boolean rtl = PdfText.isRtl(text);
        StringBuilder p = new StringBuilder("<w:p><w:pPr><w:pStyle w:val=\"").append(styleId).append("\"/>");
        if (rtl) {
            p.append("<w:bidi/>");
        }
        p.append("</w:pPr>");
        if (!text.isEmpty()) {
            p.append("<w:r>");
            if (rtl) {
                p.append("<w:rPr><w:rtl/></w:rPr>");
            }
            p.append("<w:t xml:space=\"preserve\">").append(text(text)).append("</w:t></w:r>");
        }
        return p.append("</w:p>").toString();
    }

    /** XML 文本转义，并去掉 XML 不允许的控制字符。 */
    static String text(String s) {
        StringBuilder b = new StringBuilder(s.length());
        s.codePoints().forEach(cp -> {
            switch (cp) {
                case '<' -> b.append("&lt;");
                case '>' -> b.append("&gt;");
                case '&' -> b.append("&amp;");
                case '"' -> b.append("&quot;");
                default -> {
                    if (cp == 0x9 || cp == 0xA || cp == 0xD || (cp >= 0x20 && cp <= 0xD7FF) || (cp >= 0xE000 && cp <= 0xFFFD)
                            || cp >= 0x10000) {
                        b.appendCodePoint(cp);
                    }
                }
            }
        });
        return b.toString();
    }

    private static String attr(String s) {
        return text(s == null ? "" : s);
    }

    private static void put(ZipOutputStream zip, String name, String xml) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(xml.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
    }
}
