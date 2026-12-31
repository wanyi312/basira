package com.basira.model.capability;

import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 原文坐标（doc/航迹参与交叉印证设计.md 3.1 第 2 种来源）：模型给出原文里写的坐标文字，由本类解析成经纬度。
 * 不信任模型换算的数字：文字必须能在原文中找到，经纬度只从这段文字解析。精度按给出的位数估算。
 * 支持：十进制度加方位（26.5N 56.2E、N26.5 E56.2、26.5°N, 56.2°E）、度分秒（26°34′12″N 56°15′E）、
 * 中文（北纬26.5度 东经56.2度、北纬26度34分）。没有方位的纯数字对（"26.5, 56.2"）不接受。
 */
public final class Coords {

    private Coords() {
    }

    /** 解析结果：纬度、经度、精度（公里）、原文文字。 */
    public record Parsed(double lat, double lng, double precisionKm, String text) {

        public Map<String, Object> value() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lat", lat);
            m.put("lng", lng);
            m.put("precision_km", precisionKm);
            m.put("text", text);
            return m;
        }
    }

    // 一个分量：度[分[秒]]，方位在前或在后
    private static final String NUM = "(\\d{1,3}(?:\\.\\d+)?)";
    private static final String DMS = NUM + "\\s*(?:°|度|º|deg)?\\s*(?:(\\d{1,2}(?:\\.\\d+)?)\\s*(?:′|'|分|’)\\s*)?(?:(\\d{1,2}(?:\\.\\d+)?)\\s*(?:″|′′|\"|秒|”|''|’’)\\s*)?";
    private static final Pattern AFTER = Pattern.compile(DMS + "([NSEW])\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern BEFORE = Pattern.compile("\\b([NSEW])\\s*" + DMS, Pattern.CASE_INSENSITIVE);
    private static final Pattern ZH = Pattern.compile("(北纬|南纬|东经|西经|北緯|南緯|東經|西經)\\s*" + DMS);

    /** 解析一段坐标文字；格式不对、超出范围、缺纬度或经度时返回 null。方位写在前、写在后两种写法分别尝试。 */
    public static Parsed parse(String raw) {
        if (raw == null || raw.length() > 120) {
            return null;
        }
        String s = Normalizer.normalize(raw, Normalizer.Form.NFKC).strip();
        for (Pattern p : new Pattern[] {ZH, BEFORE, AFTER}) {
            Parsed r = parse(s, p);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    private static Parsed parse(String s, Pattern p) {
        Double lat = null;
        Double lng = null;
        double prec = 0;
        Matcher m = p.matcher(s);
        while (m.find()) {
            String hemi;
            int g;
            if (p == AFTER) {
                hemi = m.group(4);
                g = 1;
            } else {
                hemi = m.group(1);
                g = 2;
            }
            double deg = Double.parseDouble(m.group(g));
            String min = m.group(g + 1);
            String sec = m.group(g + 2);
            if (min != null && (deg % 1 != 0 || Double.parseDouble(min) >= 60)) {
                return null;
            }
            if (sec != null && (min == null || Double.parseDouble(sec) >= 60)) {
                return null;
            }
            double v = deg + (min == null ? 0 : Double.parseDouble(min) / 60) + (sec == null ? 0 : Double.parseDouble(sec) / 3600);
            prec = Math.max(prec, precision(m.group(g), min, sec)); // 取两个分量中较粗的
            char h = hemisphere(hemi);
            if (h == 'N' || h == 'S') {
                if (lat != null || v > 90) {
                    return null;
                }
                lat = h == 'S' ? -v : v;
            } else {
                if (lng != null || v > 180) {
                    return null;
                }
                lng = h == 'W' ? -v : v;
            }
        }
        if (lat == null || lng == null) {
            return null;
        }
        return new Parsed(round(lat), round(lng), prec, s);
    }

    /** 核对文字出自原文（空白归一后包含）再解析。 */
    public static Parsed fromText(Object raw, String source) {
        if (!(raw instanceof String s) || source == null) {
            return null;
        }
        String n = squash(s);
        if (n.isEmpty() || !squash(source).contains(n)) {
            return null;
        }
        return parse(s);
    }

    private static String squash(String s) {
        return Normalizer.normalize(s, Normalizer.Form.NFKC).replaceAll("\\s+", " ").strip();
    }

    private static char hemisphere(String h) {
        return switch (h) {
            case "北纬", "北緯" -> 'N';
            case "南纬", "南緯" -> 'S';
            case "东经", "東經" -> 'E';
            case "西经", "西經" -> 'W';
            default -> Character.toUpperCase(h.charAt(0));
        };
    }

    /** 精度：只到度约 100 公里；小数 1 位约 10 公里、2 位约 1 公里、3 位及以上约 0.1 公里；到分约 2 公里、到秒约 0.05 公里。 */
    static double precision(String deg, String min, String sec) {
        if (sec != null) {
            return 0.05;
        }
        if (min != null) {
            return 2;
        }
        int dot = deg.indexOf('.');
        int places = dot < 0 ? 0 : deg.length() - dot - 1;
        return switch (places) {
            case 0 -> 100;
            case 1 -> 10;
            case 2 -> 1;
            default -> 0.1;
        };
    }

    private static double round(double v) {
        return Math.round(v * 1e5) / 1e5;
    }
}
