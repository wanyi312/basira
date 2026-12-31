package com.basira.model.capability;

import java.text.Normalizer;
import java.util.Locale;

/**
 * 关系证据的原文片段（评审 Z38）：模型给出的片段只作为定位提示，保存的片段一律取自原文。
 * <ol>
 *   <li>模型片段归一化后（NFKC、大小写、空白折叠）在原文中找到：取原文中对应的区间；</li>
 *   <li>找不到（模型翻译、改写或编造）：取原文中主客体提及所在的句子；</li>
 *   <li>提及位置未知时取原文开头一段。</li>
 * </ol>
 */
final class SnippetLocator {

    static final int MAX = 1000;

    record Located(String text, int start, int end, boolean exact) {
    }

    private SnippetLocator() {
    }

    /**
     * @param subjectSpan 主语提及在本段的 [start, end)，不在本段时为 null
     * @param objectSpan  宾语提及在本段的 [start, end)，不在本段时为 null
     */
    static Located locate(String segText, String hint, int[] subjectSpan, int[] objectSpan) {
        if (segText == null || segText.isEmpty()) {
            return null;
        }
        if (hint != null && !hint.isBlank()) {
            int[] found = find(segText, hint);
            if (found != null) {
                return new Located(segText.substring(found[0], found[1]), found[0], found[1], true);
            }
        }
        int from = Integer.MAX_VALUE;
        int to = -1;
        for (int[] s : new int[][] {subjectSpan, objectSpan}) {
            if (s != null && s[0] >= 0 && s[1] <= segText.length() && s[0] < s[1]) {
                from = Math.min(from, s[0]);
                to = Math.max(to, s[1]);
            }
        }
        if (to < 0) {
            from = 0;
            to = 0;
        }
        int start = sentenceStart(segText, from);
        int end = sentenceEnd(segText, to);
        if (end - start > MAX) {
            // 句子过长：以提及为中心截取
            int mid = (from + to) / 2;
            start = Math.max(0, Math.min(mid - MAX / 2, segText.length() - MAX));
            end = Math.min(segText.length(), start + MAX);
        }
        while (start < end && Character.isWhitespace(segText.charAt(start))) {
            start++;
        }
        while (end > start && Character.isWhitespace(segText.charAt(end - 1))) {
            end--;
        }
        return new Located(segText.substring(start, end), start, end, false);
    }

    /** 归一化后查找，返回原文中的 [start, end)。 */
    static int[] find(String text, String hint) {
        StringBuilder norm = new StringBuilder();
        int[] map = new int[text.length() * 4 + 1];   // 归一化字符 → 原文位置
        boolean space = true;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            int len = Character.charCount(cp);
            String n = fold(new String(Character.toChars(cp)));
            for (int k = 0; k < n.length(); k++) {
                char c = n.charAt(k);
                if (Character.isWhitespace(c)) {
                    if (space) {
                        continue;
                    }
                    c = ' ';
                    space = true;
                } else {
                    space = false;
                }
                if (norm.length() < map.length) {
                    map[norm.length()] = i;
                }
                norm.append(c);
            }
            i += len;
        }
        String h = collapse(fold(hint));
        if (h.length() < 4) {
            return null;   // 过短的片段没有核对意义
        }
        int at = norm.indexOf(h);
        if (at < 0 || at + h.length() > map.length) {
            return null;
        }
        int start = map[at];
        int lastNorm = at + h.length() - 1;
        int end = map[lastNorm] + Character.charCount(text.codePointAt(map[lastNorm]));
        return new int[] {start, end};
    }

    private static String fold(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static String collapse(String s) {
        return s.strip().replaceAll("\\s+", " ");
    }

    private static boolean boundary(char c) {
        return c == '.' || c == '!' || c == '?' || c == '。' || c == '！' || c == '？' || c == '؟' || c == '\n' || c == '؛' || c == ';';
    }

    private static int sentenceStart(String t, int from) {
        int i = Math.min(from, t.length());
        while (i > 0 && !boundary(t.charAt(i - 1))) {
            i--;
        }
        return i;
    }

    private static int sentenceEnd(String t, int to) {
        int i = Math.max(0, to);
        while (i < t.length() && !boundary(t.charAt(i))) {
            i++;
        }
        return i < t.length() ? i + 1 : i;
    }
}
