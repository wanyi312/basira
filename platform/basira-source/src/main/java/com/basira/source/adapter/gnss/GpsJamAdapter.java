package com.basira.source.adapter.gnss;

import com.basira.source.adapter.AdapterMode;
import com.basira.source.adapter.Checkpoints;
import com.basira.source.adapter.EgressHttp;
import com.basira.source.adapter.FetchResult;
import com.basira.source.adapter.HealthProbe;
import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceAdapter;
import com.basira.source.adapter.SourceContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 导航精度降级（gpsjam 每日数据，信源设计 3.3）。批量导入：每天发布一份 H3 栅格 CSV
 * （{@code hex,count_good_aircraft,count_bad_aircraft}，也接受 {@code hex_id,good,bad}），按天导入数据/知识服务的地理图层 {@code gnss_degradation}：
 * <pre>
 * {"base_url": "https://gpsjam.org/data",   // 可选，默认值；文件为 {base_url}/{YYYY-MM-DD}-h3_4.csv
 *  "resolution": "h3_4",                    // 可选
 *  "lookback_days": 3,                      // 第一次导入往前几天
 *  "max_days_per_run": 7,                   // 一轮最多补几天（中断后追赶）
 *  "min_aircraft": 20}                      // 样本量门槛：好坏合计不足时不计算降级比例
 * </pre>
 * 指标：{@code good}、{@code bad}、{@code degraded_ratio}（= bad / (good + bad)，样本不足时为空）。命名为“降级比例”而不是
 * “干扰概率”：导航精度降级不等于确有干扰。前一天的文件通常在 UTC 次日发布；还没发布（404）时本轮到此为止，不算失败。
 * 检查点记录已导入的最后一天；出口域名登记 {@code gpsjam.org}。
 */
@Component
public class GpsJamAdapter implements SourceAdapter {

    static final String LAYER = "gnss_degradation";
    static final String DEFAULT_BASE = "https://gpsjam.org/data";
    static final Pattern H3 = Pattern.compile("[0-9a-f]{15}");
    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public String name() {
        return "gpsjam";
    }

    @Override
    public String type() {
        return "gnss";
    }

    @Override
    public AdapterMode mode() {
        return AdapterMode.BATCH;
    }

    @Override
    public List<String> validateConfig(JsonNode c) {
        List<String> errors = new ArrayList<>();
        String base = c.path("base_url").asText(DEFAULT_BASE);
        if (!base.startsWith("https://") && !base.startsWith("http://")) {
            errors.add("base_url");
        }
        if (!c.path("resolution").asText("h3_4").matches("h3_[0-9]{1,2}")) {
            errors.add("resolution");
        }
        int lookback = c.path("lookback_days").asInt(3);
        int max = c.path("max_days_per_run").asInt(7);
        if (lookback < 1 || lookback > 90) {
            errors.add("lookback_days");
        }
        if (max < 1 || max > 31) {
            errors.add("max_days_per_run");
        }
        if (c.path("min_aircraft").asInt(20) < 1) {
            errors.add("min_aircraft");
        }
        return errors;
    }

    @Override
    public FetchResult fetch(SourceContext ctx, Checkpoints checkpoint) throws Exception {
        JsonNode c = ctx.config();
        LocalDate today = LocalDate.ofInstant(ctx.clock().instant(), ZoneOffset.UTC);
        Object last = checkpoint.get("-").get("last_day");
        LocalDate from = last == null ? today.minusDays(Math.max(1, c.path("lookback_days").asInt(3)))
                : LocalDate.parse(last.toString()).plusDays(1);
        int max = Math.max(1, c.path("max_days_per_run").asInt(7));
        String base = c.path("base_url").asText(DEFAULT_BASE).replaceAll("/+$", "");
        String res = c.path("resolution").asText("h3_4");
        List<RawRecord> out = new ArrayList<>();
        LocalDate imported = last == null ? null : LocalDate.parse(last.toString());
        String pending = null;
        for (LocalDate d = from; d.isBefore(today) && out.size() < max; d = d.plusDays(1)) {
            EgressHttp.Response r = ctx.http().get(URI.create(base + "/" + d + "-" + res + ".csv"), Map.of("Accept", "text/csv"));
            if (r.status() == 404) {
                pending = d.toString(); // 还没发布：下一轮再取
                break;
            }
            if (r.status() / 100 != 2) {
                throw new IllegalStateException("gpsjam returned HTTP " + r.status() + " for " + d);
            }
            out.add(new RawRecord(d.toString(), parse(d, new String(r.body(), StandardCharsets.UTF_8)), ctx.clock().instant()));
            imported = d;
        }
        Map<String, Map<String, Object>> cps = new LinkedHashMap<>();
        if (imported != null) {
            cps.put("-", Map.of("last_day", imported.toString()));
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("last_day", imported == null ? null : imported.toString());
        if (pending != null) {
            detail.put("waiting_for", pending);
        }
        return new FetchResult(out, cps, List.of(), detail);
    }

    /** CSV → {"day", "rows": [[hex, good, bad], …]}。表头不对时报错（格式变了，不能猜）。 */
    public static ObjectNode parse(LocalDate day, String csv) {
        String[] lines = csv.split("\r?\n");
        if (lines.length == 0) {
            throw new IllegalStateException("Empty gpsjam file for " + day);
        }
        String[] head = lines[0].strip().toLowerCase(Locale.ROOT).split(",");
        // 列名有两种写法（gpsjam 网站的说明与演示代码的解析不一致），都接受；其他写法报错
        int hex = indexOf(head, "hex", "hex_id");
        int good = indexOf(head, "count_good_aircraft", "good");
        int bad = indexOf(head, "count_bad_aircraft", "bad");
        if (hex < 0 || good < 0 || bad < 0) {
            throw new IllegalStateException("Unexpected gpsjam header: " + lines[0]);
        }
        ObjectNode o = JSON.createObjectNode();
        o.put("day", day.toString());
        ArrayNode rows = o.putArray("rows");
        for (int i = 1; i < lines.length; i++) {
            String l = lines[i].strip();
            if (l.isEmpty()) {
                continue;
            }
            String[] p = l.split(",");
            ArrayNode row = rows.addArray();
            row.add(p.length > hex ? p[hex].strip() : "");
            row.add(p.length > good ? p[good].strip() : "");
            row.add(p.length > bad ? p[bad].strip() : "");
        }
        return o;
    }

    private static int indexOf(String[] head, String... names) {
        for (String name : names) {
            for (int i = 0; i < head.length; i++) {
                if (head[i].strip().equals(name)) {
                    return i;
                }
            }
        }
        return -1;
    }

    @Override
    public List<Normalized> normalize(SourceContext ctx, RawRecord raw) {
        LocalDate day = LocalDate.parse(raw.payload().path("day").asText());
        int min = Math.max(1, ctx.config().path("min_aircraft").asInt(20));
        List<Normalized> out = new ArrayList<>();
        int badRows = 0;
        for (JsonNode row : raw.payload().path("rows")) {
            String h = row.get(0).asText().toLowerCase(Locale.ROOT);
            Integer good = num(row.get(1).asText());
            Integer bad = num(row.get(2).asText());
            if (!H3.matcher(h).matches() || good == null || bad == null || good < 0 || bad < 0) {
                badRows++;
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("good", good);
            m.put("bad", bad);
            int total = good + bad;
            m.put("degraded_ratio", total >= min ? Math.round(bad * 10000.0 / total) / 10000.0 : null);
            out.add(new Normalized.GeoCell(LAYER, h, day, m));
        }
        if (out.isEmpty() && badRows > 0) {
            throw new IllegalArgumentException("No valid rows in gpsjam file for " + day);
        }
        return out;
    }

    private static Integer num(String s) {
        try {
            return Integer.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Override
    public HealthProbe probe(SourceContext ctx) {
        long start = System.nanoTime();
        try {
            LocalDate d = LocalDate.ofInstant(ctx.clock().instant(), ZoneOffset.UTC).minusDays(2);
            String base = ctx.config().path("base_url").asText(DEFAULT_BASE).replaceAll("/+$", "");
            EgressHttp.Response r = ctx.http().get(URI.create(base + "/" + d + "-" + ctx.config().path("resolution").asText("h3_4") + ".csv"),
                    Map.of());
            long ms = (System.nanoTime() - start) / 1_000_000;
            return r.status() / 100 == 2 ? new HealthProbe(true, ms, r.status(), null, Map.of("day", d.toString()))
                    : new HealthProbe(false, ms, r.status(), "gpsjam returned HTTP " + r.status(), Map.of());
        } catch (Exception e) {
            return new HealthProbe(false, (System.nanoTime() - start) / 1_000_000, null, e.getMessage(), Map.of());
        }
    }
}
