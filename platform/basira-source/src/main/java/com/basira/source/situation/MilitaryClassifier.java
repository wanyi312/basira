package com.basira.source.situation;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 从普通航班中识别军机。
 *
 * <p>态势聚合服务只从 adsb.lol、airplanes.live 的军机专用接口取军机，两者对验证服务器限流或拒绝访问（演示系统同样如此），
 * 军机图层因此长期停更；而 OpenSky 的全球航班里本来就有带应答机的军机，只是没有标注。这里按三条保守的规则识别，
 * 命中任意一条即从民航、私人飞机、公务机列表移到军机列表（不复制，免得同一架飞机画两次）：
 * <ol>
 *   <li>ICAO 地址在美国军用段 ADF7C8–AFFFFF（美国民用 N 字头只用到 ADF7C7）；</li>
 *   <li>呼号是公认的军方 ICAO 电台呼号前缀加数字，如 RCH（美国空中机动司令部）、RRR（英国皇家空军）；</li>
 *   <li>机型代码只用于军机，如 C17、K35R、A400、P8。</li>
 * </ol>
 * 重点跟踪飞机（tracked_flights）不动，它们有自己的图层。规则宁缺毋滥：不识别的军机仍留在原图层，不会把民航误标为军机。
 */
public final class MilitaryClassifier {

    static final String MILITARY = "military_flights";
    private static final String[] FROM = {"commercial_flights", "private_flights", "private_jets"};

    private static final int US_MIL_START = 0xADF7C8;
    private static final int US_MIL_END = 0xAFFFFF;

    /** 军方 ICAO 电台呼号前缀，后面必须紧跟数字（如 RCH123），避免误伤以同样字母开头的民航呼号。 */
    private static final Pattern CALLSIGN = Pattern.compile("^(?:"
            + "RCH|CNV|PAT|SAM|SPAR"          // 美国：空中机动司令部、海军、陆军、专机
            + "|RRR|ASCOT"                    // 英国皇家空军
            + "|CTM|FAF"                      // 法国空军
            + "|GAF|GNY"                      // 德国空军、海军
            + "|IAM|AME|NAF|BAF|DAF|NOW|HUF|PLF|SVF|LAF" // 意、西、荷、比、丹、挪、匈、波、瑞典、立陶宛
            + "|CFC|ASY|KIWI"                 // 加拿大、澳大利亚、新西兰
            + "|NATO|MMF"                     // 北约预警机、多国加油机机队
            + "|KAF|UAF|RSF"                  // 科威特、阿联酋、沙特空军
            + ")\\d");

    /** 只用于军机的 ICAO 机型代码。 */
    private static final Set<String> TYPES = Set.of(
            "C17", "C5M", "C130", "C30J", "C27J", "A400", "KC2", "K35R", "K35E", "KC10", "K46",
            "E3TF", "E3CF", "E6", "E8", "E2", "R135", "P8", "P3", "P1", "U2", "V22", "H60", "H47", "H64",
            "F16", "F35", "F15", "F18", "F22", "EUFI", "TOR", "RFAL", "GRIF", "A10", "B52", "B1", "B2",
            "Y20");

    private MilitaryClassifier() {
    }

    /** 判定一架飞机是否为军机；不是返回 null，是则返回命中的规则（hex、callsign、type）。 */
    static String reason(String icao24, String callsign, String model) {
        if (icao24 != null && icao24.length() == 6) {
            try {
                int a = Integer.parseInt(icao24, 16);
                if (a >= US_MIL_START && a <= US_MIL_END) {
                    return "hex";
                }
            } catch (NumberFormatException ignored) {
                // 非十六进制地址，看其他规则
            }
        }
        if (callsign != null && CALLSIGN.matcher(callsign.trim().toUpperCase(Locale.ROOT)).find()) {
            return "callsign";
        }
        if (model != null && TYPES.contains(model.trim().toUpperCase(Locale.ROOT))) {
            return "type";
        }
        return null;
    }

    /** 与聚合服务的军机分类一致：fighter、tanker、cargo、recon、heli、default。 */
    static String category(String model) {
        String m = model == null ? "" : model.toUpperCase(Locale.ROOT).replace("-", "").replace(" ", "");
        if (Set.of("H60", "H47", "H64").contains(m)) {
            return "heli";
        }
        if (Set.of("K35R", "K35E", "KC10", "K46").contains(m)) {
            return "tanker";
        }
        if (Set.of("F16", "F35", "F15", "F18", "F22", "EUFI", "TOR", "RFAL", "GRIF", "A10").contains(m)) {
            return "fighter";
        }
        if (Set.of("B52", "B1", "B2").contains(m)) {
            return "bomber";
        }
        if (Set.of("C17", "C5M", "C130", "C30J", "C27J", "A400", "KC2", "V22", "Y20").contains(m)) {
            return "cargo";
        }
        if (Set.of("E3TF", "E3CF", "E6", "E8", "E2", "R135", "P8", "P3", "P1", "U2").contains(m)) {
            return "recon";
        }
        return "default";
    }

    /** 就地改写一档态势数据；返回移入军机列表的架数。 */
    public static int apply(ObjectNode root) {
        ArrayNode mil = root.get(MILITARY) instanceof ArrayNode a ? a : root.putArray(MILITARY);
        // 军机接口取不到时聚合服务沿用旧数据：同一架飞机以 OpenSky 的新位置为准
        Map<String, Integer> index = new HashMap<>();
        for (int i = 0; i < mil.size(); i++) {
            index.putIfAbsent(mil.get(i).path("icao24").asText("").toLowerCase(Locale.ROOT), i);
        }
        int moved = 0;
        for (String list : FROM) {
            if (!(root.get(list) instanceof ArrayNode arr)) {
                continue;
            }
            for (int i = arr.size() - 1; i >= 0; i--) {
                if (!(arr.get(i) instanceof ObjectNode f)) {
                    continue;
                }
                String hex = f.path("icao24").asText("").toLowerCase(Locale.ROOT);
                String why = reason(hex, f.path("callsign").asText(null), f.path("model").asText(null));
                if (why == null) {
                    continue;
                }
                arr.remove(i);
                f.put("type", "military_flight");
                f.put("military_type", category(f.path("model").asText(null)));
                f.put("military_reason", why);
                Integer at = hex.isEmpty() ? null : index.get(hex);
                if (at != null) {
                    mil.set(at, f);   // 同一架只画一次
                } else {
                    if (!hex.isEmpty()) {
                        index.put(hex, mil.size());
                    }
                    mil.add(f);
                }
                moved++;
            }
        }
        return moved;
    }
}
