package com.basira.biz.track;

import com.basira.biz.alert.AlertRuleService;
import com.basira.biz.alert.AlertService;
import com.basira.biz.config.BizProperties;
import com.basira.biz.support.OrgScope;
import com.basira.biz.support.Sql;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 航迹规则（4.3）。航迹点是公共数据，规则属于各组织（经数据库函数读取所有组织已发布的航迹规则），命中后的告警归规则所属组织。
 * 每条航迹的上一个点保存在 {@code biz_track_last}（用于计算间隔、爬升率、航向变化），每条规则在时间窗口内的命中时间保存在
 * {@code biz_rule_window}（{@link com.basira.biz.rule.RuleWindow}，与其他规则、试运行相同的滑动窗口）。设计中两者放在 Redis，这里放在数据库，按 track_key 分区消费保证同一航迹顺序处理。
 */
public class TrackService {

    private com.basira.biz.rule.FactLog factLog;

    /** 事实日志（规则试运行用，按航迹抽样）。 */
    public void setFactLog(com.basira.biz.rule.FactLog factLog) {
        this.factLog = factLog;
    }

    private TrackFeatureStore features;

    /** 航迹特征（交叉印证用，doc/航迹参与交叉印证设计.md 3.3）。 */
    public void setFeatureStore(TrackFeatureStore features) {
        this.features = features;
    }

    private com.basira.biz.corroboration.CorroborationWatch corroborationWatch;

    /** 航迹出现新特征时登记相关关系重新印证（doc/航迹参与交叉印证设计.md 4.1）。 */
    public void setCorroborationWatch(com.basira.biz.corroboration.CorroborationWatch w) {
        this.corroborationWatch = w;
    }

    private static final Logger log = LoggerFactory.getLogger(TrackService.class);

    /** {@code category}：细分类别（民航、私人、公务机、军机、重点跟踪；船舶为船型），来自态势全球航迹，可为空。 */
    /** {@code archive}：false 为只供规则判断、不保存的点（态势全球航迹），试运行事实记录得更稀。 */
    public record Point(Instant ts, double lat, double lng, Integer altitudeFt, Double speedKt, Double headingDeg, String callsign,
                        String squawk, String category, boolean archive) {
    }

    private record Rules(Instant loadedAt, List<AlertRuleService.Rule> list) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final AlertRuleService ruleService;
    private final AlertService alerts;
    private final OrgScope orgScope;
    private final BizProperties props;
    private final Clock clock;
    private final com.basira.biz.support.OrgStatus orgStatus;
    private final com.basira.biz.outbound.Outbound outbound;
    private volatile Rules rules;

    public TrackService(JdbcTemplate jdbc, TransactionTemplate tx, AlertRuleService ruleService, AlertService alerts,
                        OrgScope orgScope, BizProperties props, Clock clock,
                        com.basira.biz.support.OrgStatus orgStatus, com.basira.biz.outbound.Outbound outbound) {
        this.orgStatus = orgStatus;
        this.outbound = outbound;
        this.jdbc = jdbc;
        this.tx = tx;
        this.ruleService = ruleService;
        this.alerts = alerts;
        this.orgScope = orgScope;
        this.props = props;
        this.clock = clock;
        this.ruleWindow = new com.basira.biz.rule.RuleWindow(jdbc, clock);
    }

    private final com.basira.biz.rule.RuleWindow ruleWindow;

    static final String SEGMENT_TASK = "track-segment";

    /** 异步任务：保留告警引用的航迹段。 */
    public com.basira.biz.outbound.Outbound.Task segmentTask(com.basira.biz.client.DataClient data) {
        return new com.basira.biz.outbound.Outbound.Task() {
            @Override
            public String kind() {
                return SEGMENT_TASK;
            }

            @Override
            public void execute(String jobId, Map<String, Object> p) {
                data.retainTrack(String.valueOf(p.get("track_key")), Map.of("from", p.get("from"), "to", p.get("to"),
                        "ref_type", "alert", "ref_id", p.get("alert_id"), "reason", "track anomaly alert"), "biz:" + jobId);
            }
        };
    }

    public void invalidate() {
        rules = null;
    }

    private List<AlertRuleService.Rule> rules() {
        Rules r = rules;
        if (r == null || r.loadedAt().plus(props.getWatchRefresh()).isBefore(clock.instant())) {
            List<AlertRuleService.Rule> list = new ArrayList<>();
            jdbc.query("SELECT org_id, id, version, type, definition::text FROM biz_track_rules()", rs -> {
                try {
                    list.add(ruleService.parseRow(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4), rs.getString(5)));
                } catch (RuntimeException e) {
                    log.warn("Skipping unparsable track rule {}: {}", rs.getString(2), e.toString());
                }
            });
            r = new Rules(clock.instant(), list);
            rules = r;
        }
        return r.list().stream().filter(x -> !orgStatus.isDisabled(x.orgId())).toList();
    }

    public static Point parse(Map<?, ?> m) {
        try {
            Object ts = m.get("ts");
            Object lat = m.get("lat");
            Object lng = m.get("lng");
            if (ts == null || !(lat instanceof Number la) || !(lng instanceof Number lo)) {
                return null;
            }
            return new Point(Instant.parse(ts.toString()), la.doubleValue(), lo.doubleValue(),
                    m.get("altitude_ft") instanceof Number a ? a.intValue() : null,
                    m.get("speed_kt") instanceof Number s ? s.doubleValue() : null,
                    m.get("heading_deg") instanceof Number h ? h.doubleValue() : null,
                    m.get("callsign") == null ? null : m.get("callsign").toString().strip(),
                    m.get("squawk") == null ? null : m.get("squawk").toString(),
                    m.get("category") == null ? null : m.get("category").toString(),
                    !Boolean.FALSE.equals(m.get("archive")));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 处理一批航迹点。@return 产生或合并的告警数 */
    public int batch(String trackKey, String trackKind, List<Point> raw) {
        if (trackKey == null || raw.isEmpty()) {
            return 0;
        }
        List<Point> points = new ArrayList<>(raw);
        points.sort(Comparator.comparing(Point::ts));
        Point prev = last(trackKey);
        TrackIdentity.LastCallsign cs = lastCallsign(trackKey);
        TrackFeatures.Turn turn = lastTurn(trackKey);
        List<TrackFeatureStore.Hit> hits = new ArrayList<>();
        List<AlertRuleService.Rule> rs = rules();
        // 每条规则本批命中的次数和最后一个命中点
        Map<AlertRuleService.Rule, Object[]> matched = new LinkedHashMap<>();
        for (Point p : points) {
            if (prev != null && !p.ts().isAfter(prev.ts())) {
                continue; // 乱序或重复的点
            }
            if (prev != null && samePosition(p, prev)) {
                // 只比位置和高度：速度在库里按 REAL 保存，精度与来源不同，不能逐位比较
                if (Objects.equals(p.altitudeFt(), prev.altitudeFt())) {
                    // 来源尚未刷新，同一位置被再次取到：不当作新点。上一个点保留首次取到的时间，
                    // 否则几分钟的变化会被压进最后一个采集间隔，爬升率被放大（误报“高空急速下降”）
                    continue;
                }
                if (p.altitudeFt() != null && prev.altitudeFt() != null
                        && Math.abs(p.altitudeFt() - prev.altitudeFt()) > ALTITUDE_GLITCH_FT) {
                    // 位置没动、高度却大幅跳变：数据错误（同一位置给了两个高度），不参与判断
                    continue;
                }
            }
            if (prev != null && jump(trackKind, prev, p)) {
                // 推算速度不可能（多架飞机共用一个地址、或坏点）：从这个点起当作新航迹的起点，
                // 不和上一个点计算爬升率、航向变化、呼号变化，避免误报“高空急速下降”“呼号变更”
                prev = null;
                cs = null;
            }
            Map<String, Object> base = facts(trackKind, p, prev);
            cs = TrackIdentity.apply(base, trackKind, trackKey, p.callsign(), p.altitudeFt(), p.ts(), cs);
            TrackFeatures.Detected det = TrackFeatures.detect(trackKind, p, prev, base, turn);
            turn = det.turn();
            det.features().forEach((f, d) -> hits.add(new TrackFeatureStore.Hit(f, p.ts(), d, p.lat(), p.lng())));
            if (factLog != null) {
                factLog.track(trackKey, base, p.ts(), p.archive());
            }
            for (AlertRuleService.Rule r : rs) {
                if (r.def().matches(base, props.getRegexTimeoutMs())) {
                    Object[] m = matched.computeIfAbsent(r, k -> new Object[] {new ArrayList<Instant>(), null, null});
                    @SuppressWarnings("unchecked")
                    List<Instant> ts = (List<Instant>) m[0];
                    ts.add(p.ts());
                    m[1] = p;
                    m[2] = base;
                }
            }
            prev = p;
        }
        if (prev != null) {
            saveLast(trackKey, prev, cs, turn);
        }
        if (features != null && !hits.isEmpty()) {
            try {
                features.record(trackKey, trackKind, hits);
            } catch (RuntimeException ex) {
                // 特征只供研判使用，写入失败不影响告警
                log.warn("Track features of {} not recorded: {}", trackKey, ex.toString());
            }
            if (corroborationWatch != null) {
                corroborationWatch.onFeatures(trackKey, hits);
            }
        }
        int n = 0;
        for (Map.Entry<AlertRuleService.Rule, Object[]> e : matched.entrySet()) {
            AlertRuleService.Rule r = e.getKey();
            @SuppressWarnings("unchecked")
            List<Instant> times = (List<Instant>) e.getValue()[0];
            int count = times.size();
            Point p = (Point) e.getValue()[1];
            @SuppressWarnings("unchecked")
            Map<String, Object> hitFacts = (Map<String, Object>) e.getValue()[2];
            try {
                Boolean hit = orgScope.call(r.orgId(), () -> tx.execute(s -> {
                    // 滑动窗口计数，与内容规则、试运行相同（评审 Z54；原来是固定窗口）
                    if (!ruleWindow.hit(r.def(), r.id(), "track:" + trackKey, times)) {
                        return false;
                    }
                    Map<String, Object> subject = new LinkedHashMap<>();
                    subject.put("type", "track");
                    subject.put("track_key", trackKey);
                    subject.put("track_kind", trackKind);
                    subject.put("callsign", p.callsign());
                    if (p.category() != null) {
                        subject.put("category", p.category());
                    }
                    Map<String, Object> evidence = new LinkedHashMap<>();
                    evidence.put("ts", p.ts().toString());
                    evidence.put("lat", p.lat());
                    evidence.put("lng", p.lng());
                    evidence.put("altitude_ft", p.altitudeFt());
                    evidence.put("speed_kt", p.speedKt());
                    evidence.put("points_matched", count);
                    // 身份不符（doc/身份不符航迹规则设计.md）：命中项、变化前的呼号、注册国、运营国
                    Map<String, Object> identity = TrackIdentity.evidence(hitFacts);
                    if (identity != null) {
                        evidence.put("identity", identity);
                    }
                    String name = p.callsign() == null || p.callsign().isEmpty() ? trackKey : p.callsign() + " (" + trackKey + ")";
                    java.util.Optional<String> alertId = alerts.hit(r, "track:" + trackKey, subject, r.def().name() + "：" + name,
                            evidence, p.ts());
                    // 告警引用的航迹段：异步请求数据/知识服务保留（同一告警、同一航迹只保留一次）
                    alertId.ifPresent(id -> outbound.enqueue(SEGMENT_TASK, id, Map.of("track_key", trackKey, "alert_id", id,
                            "from", p.ts().minus(props.getTrackSegmentBefore()).toString(), "to", p.ts().plusSeconds(60).toString())));
                    return alertId.isPresent();
                }));
                if (Boolean.TRUE.equals(hit)) {
                    n++;
                }
            } catch (RuntimeException ex) {
                // 一个组织的规则出错不影响其他组织
                log.warn("Track rule {} of {} failed on {}: {}", r.id(), r.orgId(), trackKey, ex.toString());
            }
        }
        return n;
    }

    /** 推算地速超过此值（节）视为跳点：航空器 1500（超出现役飞机的巡航速度），船舶 100。 */
    static final double MAX_AIR_KT = 1500;
    static final double MAX_VESSEL_KT = 100;
    /** 距离小于此值（公里）的不判断跳点：位置噪声和极短间隔会让推算速度失真。 */
    static final double JUMP_MIN_KM = 5;

    public static boolean jump(String kind, Point a, Point b) {
        double km = com.basira.biz.fusionsession.TrackSummary.haversine(new double[] {a.lat(), a.lng()}, new double[] {b.lat(), b.lng()});
        if (km < JUMP_MIN_KM) {
            return false;
        }
        double hours = Math.max(Duration.between(a.ts(), b.ts()).toMillis(), 1000) / 3_600_000.0;
        return km / 1.852 / hours > ("VESSEL".equals(kind) ? MAX_VESSEL_KT : MAX_AIR_KT);
    }

    /** 位置不变时高度变化超过此值视为数据错误。 */
    static final int ALTITUDE_GLITCH_FT = 1000;

    static boolean samePosition(Point a, Point b) {
        return Math.abs(a.lat() - b.lat()) < 1e-6 && Math.abs(a.lng() - b.lng()) < 1e-6;
    }

    static Map<String, Object> facts(String kind, Point p, Point prev) {
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("position", List.of(new double[] {p.lat(), p.lng()}));
        f.put("ground_speed_kt", p.speedKt());
        f.put("altitude_ft", p.altitudeFt());
        f.put("track_kind", kind);
        f.put("callsign", p.callsign());
        f.put("squawk", p.squawk());
        f.put("category", p.category());
        if (prev != null) {
            double minutes = Duration.between(prev.ts(), p.ts()).toMillis() / 60_000.0;
            f.put("gap_minutes", minutes);
            if (minutes > 0 && p.altitudeFt() != null && prev.altitudeFt() != null) {
                f.put("climb_fpm", (p.altitudeFt() - prev.altitudeFt()) / minutes);
            }
            if (p.headingDeg() != null && prev.headingDeg() != null) {
                double d = Math.abs(p.headingDeg() - prev.headingDeg()) % 360;
                f.put("heading_change_deg", d > 180 ? 360 - d : d);
            }
        }
        return f;
    }

    private Point last(String key) {
        return jdbc.query("SELECT * FROM biz_track_last WHERE track_key = ?", (rs, i) -> new Point(Sql.instant(rs, "ts"),
                rs.getDouble("lat"), rs.getDouble("lng"), Sql.integer(rs, "altitude_ft"), Sql.dbl(rs, "speed_kt"),
                Sql.dbl(rs, "heading_deg"), null, null, null, true), key).stream().findFirst().orElse(null);
    }

    private TrackIdentity.LastCallsign lastCallsign(String key) {
        return jdbc.query("SELECT callsign, callsign_at FROM biz_track_last WHERE track_key = ? AND callsign IS NOT NULL",
                (rs, i) -> new TrackIdentity.LastCallsign(rs.getString(1), Sql.instant(rs, "callsign_at")), key)
                .stream().findFirst().orElse(null);
    }

    private TrackFeatures.Turn lastTurn(String key) {
        return jdbc.query("SELECT turn_deg, turn_since, turn_lat, turn_lng FROM biz_track_last WHERE track_key = ? AND turn_since IS NOT NULL",
                (rs, i) -> new TrackFeatures.Turn(rs.getDouble(1), Sql.instant(rs, "turn_since"), rs.getDouble(3), rs.getDouble(4)), key)
                .stream().findFirst().orElse(null);
    }

    private void saveLast(String key, Point p, TrackIdentity.LastCallsign cs, TrackFeatures.Turn turn) {
        jdbc.update("""
                INSERT INTO biz_track_last (track_key, ts, lat, lng, altitude_ft, speed_kt, heading_deg, callsign, callsign_at,
                  turn_deg, turn_since, turn_lat, turn_lng)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (track_key) DO UPDATE SET ts = EXCLUDED.ts, lat = EXCLUDED.lat, lng = EXCLUDED.lng,
                  altitude_ft = EXCLUDED.altitude_ft, speed_kt = EXCLUDED.speed_kt, heading_deg = EXCLUDED.heading_deg,
                  callsign = coalesce(EXCLUDED.callsign, biz_track_last.callsign),
                  callsign_at = coalesce(EXCLUDED.callsign_at, biz_track_last.callsign_at),
                  turn_deg = EXCLUDED.turn_deg, turn_since = EXCLUDED.turn_since, turn_lat = EXCLUDED.turn_lat, turn_lng = EXCLUDED.turn_lng
                WHERE biz_track_last.ts < EXCLUDED.ts""", key, Sql.ts(p.ts()), p.lat(), p.lng(), p.altitudeFt(), p.speedKt(),
                p.headingDeg(), cs == null ? null : cs.callsign(), cs == null ? null : Sql.ts(cs.at()),
                turn == null ? null : turn.deg(), turn == null ? null : Sql.ts(turn.since()), turn == null ? null : turn.lat(),
                turn == null ? null : turn.lng());
    }
}
