package com.basira.model.eval;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 评测指标：chrF（翻译、摘要）、F1（实体抽取）、WER/CER（语音转写）。取值 0–1（WER 越小越好）。 */
public final class Metrics {

    private Metrics() {
    }

    /** chrF（字符 1–6 元组，β = 2；去掉空白）。 */
    public static double chrF(String hypothesis, String reference) {
        String h = normalize(hypothesis).replaceAll("\\s+", "");
        String r = normalize(reference).replaceAll("\\s+", "");
        if (h.isEmpty() && r.isEmpty()) {
            return 1;
        }
        if (h.isEmpty() || r.isEmpty()) {
            return 0;
        }
        double precision = 0;
        double recall = 0;
        int orders = 0;
        for (int n = 1; n <= 6; n++) {
            Map<String, Integer> hg = grams(h, n);
            Map<String, Integer> rg = grams(r, n);
            if (hg.isEmpty() || rg.isEmpty()) {
                continue;
            }
            int match = 0;
            for (Map.Entry<String, Integer> e : hg.entrySet()) {
                match += Math.min(e.getValue(), rg.getOrDefault(e.getKey(), 0));
            }
            precision += (double) match / total(hg);
            recall += (double) match / total(rg);
            orders++;
        }
        if (orders == 0) {
            return 0;
        }
        precision /= orders;
        recall /= orders;
        double b2 = 4;
        return precision + recall == 0 ? 0 : (1 + b2) * precision * recall / (b2 * precision + recall);
    }

    /** 词错误率：中文、日文等按字计算（即字错误率），其他按空白分词。 */
    public static double wer(String hypothesis, String reference) {
        List<String> r = tokens(reference);
        List<String> h = tokens(hypothesis);
        if (r.isEmpty()) {
            return h.isEmpty() ? 0 : 1;
        }
        int[] prev = new int[h.size() + 1];
        int[] cur = new int[h.size() + 1];
        for (int j = 0; j <= h.size(); j++) {
            prev[j] = j;
        }
        for (int i = 1; i <= r.size(); i++) {
            cur[0] = i;
            for (int j = 1; j <= h.size(); j++) {
                int sub = prev[j - 1] + (r.get(i - 1).equals(h.get(j - 1)) ? 0 : 1);
                cur[j] = Math.min(sub, Math.min(prev[j] + 1, cur[j - 1] + 1));
            }
            int[] t = prev;
            prev = cur;
            cur = t;
        }
        return (double) prev[h.size()] / r.size();
    }

    /** 集合 F1：{@code [precision, recall, f1]}。元素为“类型|文本”（文本已归一）。 */
    public static double[] f1(Set<String> predicted, Set<String> reference) {
        if (predicted.isEmpty() && reference.isEmpty()) {
            return new double[] {1, 1, 1};
        }
        Set<String> tp = new HashSet<>(predicted);
        tp.retainAll(reference);
        double p = predicted.isEmpty() ? 0 : (double) tp.size() / predicted.size();
        double r = reference.isEmpty() ? 0 : (double) tp.size() / reference.size();
        return new double[] {p, r, p + r == 0 ? 0 : 2 * p * r / (p + r)};
    }

    public static String entityKey(String type, String text) {
        return (type == null ? "" : type.toLowerCase(Locale.ROOT)) + "|" + normalize(text).replaceAll("\\s+", " ");
    }

    static String normalize(String s) {
        return s == null ? "" : java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }

    static List<String> tokens(String s) {
        String n = normalize(s).replaceAll("[\\p{Punct}，。！？、；：“”‘’（）《》]", " ");
        List<String> out = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        n.codePoints().forEach(c -> {
            Character.UnicodeScript sc = Character.UnicodeScript.of(c);
            boolean cjk = sc == Character.UnicodeScript.HAN || sc == Character.UnicodeScript.HIRAGANA
                    || sc == Character.UnicodeScript.KATAKANA || sc == Character.UnicodeScript.HANGUL;
            if (Character.isWhitespace(c) || cjk) {
                if (word.length() > 0) {
                    out.add(word.toString());
                    word.setLength(0);
                }
                if (cjk) {
                    out.add(new String(Character.toChars(c)));
                }
            } else {
                word.appendCodePoint(c);
            }
        });
        if (word.length() > 0) {
            out.add(word.toString());
        }
        return out;
    }

    private static Map<String, Integer> grams(String s, int n) {
        Map<String, Integer> m = new HashMap<>();
        int[] cps = s.codePoints().toArray();
        for (int i = 0; i + n <= cps.length; i++) {
            m.merge(new String(cps, i, n), 1, Integer::sum);
        }
        return m;
    }

    private static int total(Map<String, Integer> m) {
        return m.values().stream().mapToInt(Integer::intValue).sum();
    }
}
