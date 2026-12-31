package com.basira.source.text;

import java.text.Normalizer;
import org.jsoup.Jsoup;
import org.jsoup.safety.Safelist;

/**
 * 文本清洗（《信源服务详细设计》2.2）：去除 HTML 标签和脚本、控制字符和不可见字符，Unicode NFC 规范化，合并空白。
 * 阿拉伯文的从右到左标记（RLM、ALM 等）也属于不可见格式字符，一并去除；显示方向由前端按语种处理。
 */
public final class TextCleaner {

    private TextCleaner() {
    }

    /** HTML 片段 → 纯文本（段落之间保留换行）。 */
    public static String htmlToText(String html) {
        if (html == null || html.isBlank()) {
            return "";
        }
        String withBreaks = html.replaceAll("(?i)<\\s*(br|/p|/div|/li|/h[1-6])\\s*/?>", "\n");
        String text = Jsoup.clean(withBreaks, "", Safelist.none(), new org.jsoup.nodes.Document.OutputSettings().prettyPrint(false));
        return clean(org.jsoup.parser.Parser.unescapeEntities(text, false));
    }

    public static String clean(String s) {
        if (s == null) {
            return null;
        }
        String n = Normalizer.normalize(s, Normalizer.Form.NFC);
        StringBuilder sb = new StringBuilder(n.length());
        n.codePoints().forEach(cp -> {
            int t = Character.getType(cp);
            if (cp == '\n' || cp == '\t') {
                sb.append(cp == '\t' ? ' ' : '\n');
            } else if (t == Character.CONTROL || t == Character.FORMAT || t == Character.UNASSIGNED
                    || t == Character.PRIVATE_USE || t == Character.SURROGATE) {
                // 跳过
            } else if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                sb.append(' ');
            } else {
                sb.appendCodePoint(cp);
            }
        });
        return sb.toString().replaceAll("[ ]{2,}", " ").replaceAll(" *\n[ \n]*", "\n").trim();
    }
}
