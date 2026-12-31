package com.basira.biz.corroboration;

import com.basira.biz.client.DataClient;
import com.basira.biz.fusionsession.TrackSummary;
import com.basira.biz.track.TrackFeatureStore;
import com.basira.biz.track.TrackLinks;
import com.basira.biz.track.TrackService;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 航迹参与交叉印证（doc/航迹参与交叉印证设计.md 第 4 章）：为一条关系找相关航迹，算锚点、空间和行为两个维度。
 * <ul>
 *   <li>候选航迹：两端实体对应的航迹（{@link TrackLinks}）；证据有可对应的手法时，再加上关系涉及的有坐标地点附近、
 *       时间窗内出现了所需特征的航迹。"附近正好有飞机"不够：没有所需特征也没有身份对应的航迹不作候选（第 8 章风险）。</li>
 *   <li>锚点：身份（航迹对应关系的一端）、空间（最近距离在阈值加坐标精度以内）、行为（证据的手法对应的特征在时间窗内出现）。
 *       锚点数达到规则集的下限（默认 2）才计入印证；只有一个锚点的列为弱关联候选，不加分（T2）。</li>
 *   <li>航迹只加分，不改关系层级（T1）。</li>
 * </ul>
 * 只读公共航迹；本类不写库，结果由 {@link Corroborator} 保存。
 */
public class TrackCorroboration {

    private static final Logger log = LoggerFactory.getLogger(TrackCorroboration.class);
    public static final String FAMILY = "air_picture";
    /** 按地点找有特征的航迹时，在两倍阈值之外再放宽的范围（特征可能出现在离最近点较远的地方）。 */
    static final double FEATURE_MARGIN_KM = 100;
    /** 数据服务单次查询航迹点的最长时间段。 */
    static final Duration MAX_POINTS_WINDOW = Duration.ofHours(24);
    /** 判断"正在靠近"时，取最近点之前距离至少大这么多的点。 */
    static final double APPROACH_MIN_KM = 1;
    /** 没有坐标精度时按这个值（公里）计。 */
    static final double DEFAULT_PRECISION_KM = 0;
    /** 空间不是"正在靠近"时的最高分（4.3）。 */
    static final double NOT_APPROACHING_CAP = 0.7;
    /** 保留的航迹段在最近点前后各留这么长。 */
    static final Duration SEGMENT_PAD = Duration.ofHours(1);

    public static final Map<String, String> FEATURE_NAMES = Map.of(
            "emergency_squawk", "紧急应答码", "rapid_descent", "急速下降", "low_altitude", "低空",
            "callsign_change", "呼号变更", "identity_mismatch", "身份不符", "placeholder_address", "占位地址",
            "transponder_gap", "信号中断", "loiter", "绕圈", "ais_dark", "AIS 中断");
    static final Map<String, String> ANCHOR_NAMES = Map.of("identity", "身份", "space", "空间", "behavior", "行为");

    public record Location(String entityId, String label, double lat, double lng, double precisionKm) {
    }

    public record Endpoint(String entityId, String label, Map<String, ?> identifiers) {
    }

    /** 规则集 behavior_map 的一项：手法对应的航迹特征，any 为任一满足，否则全部满足。 */
    public record BehaviorRule(String methodTag, List<String> features, boolean any) {
        boolean satisfiedBy(Set<String> fs) {
            return any ? features.stream().anyMatch(fs::contains) : fs.containsAll(features);
        }
    }

    public record Params(double windowHours, double spaceKm, double vectorToleranceDeg, int minAnchors, int maxCandidates,
                         List<BehaviorRule> behaviorMap) {
    }

    /** 航迹离某地点最近的一点；bearingDelta 为靠近时航向与指向地点方位的差（没有靠近过程时为 null）。 */
    public record Closest(int index, double km, Instant at, Double bearingDelta, boolean approaching) {
    }

    /** 一条相关航迹。counted 为锚点数达到下限（计入印证）；spaceScore 只在有地点时有值。 */
    public record Match(String trackKey, String kind, String callsign, boolean counted, List<String> anchors, String linkStrength,
                        String entityId, String locationId, Double closestKm, Instant closestAt, Double bearingDelta, Boolean approaching,
                        List<String> features, List<String> methods, Instant segmentFrom, Instant segmentTo, Double spaceScore, String note) {
    }

    /** space、behavior 为维度（score、note），null 表示缺失；times 为计入的航迹的相关时刻。 */
    public record Outcome(List<Match> tracks, Map<String, Object> space, Map<String, Object> behavior, List<Instant> times,
                          List<Watch> watches) {
        public List<Match> counted() {
            return tracks.stream().filter(Match::counted).toList();
        }
    }

    /** 关注点：航迹侧触发用（biz_corroboration_watch）。 */
    public record Watch(String kind, String trackKey, Double lat, Double lng, Double radiusKm, Instant from, Instant to) {
    }

    private final DataClient data;
    private final TrackLinks links;
    private final TrackFeatureStore features;

    public TrackCorroboration(DataClient data, TrackLinks links, TrackFeatureStore features) {
        this.data = data;
        this.links = links;
        this.features = features;
    }

    private record Candidate(String trackKey, String kind, String linkStrength, String entityId) {
    }

    /**
     * @param ends        关系两端（有识别码时可对应航迹）
     * @param locs        关系涉及的有坐标地点
     * @param methodTags  证据上的手法标签
     * @param evidenceAt  证据的采集时间（没有时不找航迹）
     */
    public Outcome evaluate(List<Endpoint> ends, List<Location> locs, Set<String> methodTags, List<Instant> evidenceAt, Params p) {
        if (evidenceAt.isEmpty()) {
            return new Outcome(List.of(), null, null, List.of(), List.of());
        }
        Instant first = evidenceAt.stream().min(Instant::compareTo).orElseThrow();
        Instant last = evidenceAt.stream().max(Instant::compareTo).orElseThrow();
        Duration w = Duration.ofMinutes(Math.round(p.windowHours() * 60));
        Instant from = first.minus(w);
        Instant to = last.plus(w);
        List<BehaviorRule> rules = mappable(methodTags, p.behaviorMap());

        // 候选：先身份对应，再地点附近有特征的航迹
        Map<String, Candidate> cands = new LinkedHashMap<>();
        List<Watch> watches = new ArrayList<>();
        for (Endpoint e : ends) {
            for (TrackLinks.Link l : links.forEntity(e.identifiers(), from, to)) {
                cands.putIfAbsent(l.trackKey(), new Candidate(l.trackKey(), l.kind(), l.strength(), e.entityId()));
                watches.add(new Watch("track", l.trackKey(), null, null, null, from, to));
            }
        }
        // 按地点找到的航迹没有身份对应，要计入必须再有行为锚点：所以只在证据有可对应的手法时才按地点找，
        // 并且只要已经出现了所需特征的航迹（繁忙空域里起降的低空等特征很多，不能逐条取点）。
        // 关系一端是有识别码的平台时不按地点找：附近的其他航迹是别的飞机或船（2026-12-30 评估：情报说 ZABEEL03，
        // 附近机场等待盘旋的民航班机凭空间 + 行为计入，把关系推到了 strong）
        boolean identified = ends.stream().anyMatch(e -> TrackLinks.identified(e.identifiers()));
        if (!rules.isEmpty() && !identified) {
            for (Location loc : locs) {
                double reach = 2 * (p.spaceKm() + loc.precisionKm());
                watches.add(new Watch("geo", null, loc.lat(), loc.lng(), reach, from, to));
                for (TrackFeatureStore.Nearby n : features.near(loc.lat(), loc.lng(), reach + FEATURE_MARGIN_KM, from, to, 500)) {
                    if (rules.stream().anyMatch(r -> r.satisfiedBy(n.features()))) {
                        cands.putIfAbsent(n.trackKey(), new Candidate(n.trackKey(), n.kind(), null, null));
                    }
                }
            }
        }
        List<Candidate> list = new ArrayList<>(cands.values());
        if (list.size() > p.maxCandidates()) {
            list = list.subList(0, p.maxCandidates());
        }

        List<Match> out = new ArrayList<>();
        for (Candidate c : list) {
            Match m = match(c, locs, rules, first, last, from, to, p);
            if (m != null) {
                out.add(m);
            }
        }
        List<Match> counted = out.stream().filter(Match::counted).toList();
        Map<String, Object> space = null;
        Map<String, Object> behavior = null;
        if (!counted.isEmpty() && !locs.isEmpty()) {
            Match best = counted.stream().filter(m -> m.spaceScore() != null)
                    .max(java.util.Comparator.comparingDouble(Match::spaceScore)).orElse(null);
            if (best != null) {
                space = dim(best.spaceScore(), String.format("航迹 %s 最近距离%s %.1f 公里（阈值 %.0f 公里%s）%s", label(best),
                        locName(locs, best.locationId()), best.closestKm(), p.spaceKm(), precisionNote(locs, best.locationId()),
                        best.approaching() ? "，正在靠近" : "，不是正在靠近，最高 " + NOT_APPROACHING_CAP));
            }
        }
        if (!counted.isEmpty() && !rules.isEmpty()) {
            Set<String> ok = new TreeSet<>();
            counted.forEach(m -> ok.addAll(m.methods()));
            Set<String> wanted = new TreeSet<>();
            rules.forEach(r -> wanted.add(r.methodTag()));
            behavior = dim((double) ok.size() / wanted.size(), "手法 " + wanted + " 中，" + ok.size() + " 个有对应的航迹特征"
                    + (ok.isEmpty() ? "" : " " + ok));
        }
        List<Instant> times = new ArrayList<>();
        counted.forEach(m -> times.add(m.closestAt() != null ? m.closestAt() : m.segmentFrom()));
        return new Outcome(out, space, behavior, times, watches);
    }

    private Match match(Candidate c, List<Location> locs, List<BehaviorRule> rules, Instant first, Instant last, Instant from, Instant to,
                        Params p) {
        Set<String> fs = features.features(c.trackKey(), from, to);
        // 行为锚点：关系有坐标地点时，特征必须出现在其中某个地点附近（阈值 + 坐标精度以内）。
        // 2026-12-30 评估：情报说在富查伊拉绕圈，航迹在 80 公里外的迪拜以南绕圈，仅凭呼号和"时间窗内有绕圈"就计入了
        Set<String> fsHere = fs;
        if (!locs.isEmpty() && !rules.isEmpty()) {
            fsHere = new java.util.TreeSet<>();
            for (Location loc : locs) {
                fsHere.addAll(features.featuresNear(c.trackKey(), loc.lat(), loc.lng(), p.spaceKm() + loc.precisionKm(), from, to));
            }
        }
        List<String> methods = new ArrayList<>();
        boolean elsewhere = false;
        for (BehaviorRule r : rules) {
            if (r.satisfiedBy(fsHere)) {
                methods.add(r.methodTag());
            } else if (r.satisfiedBy(fs)) {
                elsewhere = true;
            }
        }
        // 空间：取最近点；时间段过长时以证据时间为中心截取（数据服务单次最长 24 小时）
        Closest best = null;
        Location bestLoc = null;
        String callsign = null;
        List<TrackService.Point> pts = List.of();
        if (!locs.isEmpty()) {
            pts = points(c.trackKey(), from, to, first, last);
            for (Location loc : locs) {
                Closest cl = closest(c.kind(), pts, loc.lat(), loc.lng(), p.vectorToleranceDeg());
                if (cl != null && (best == null || cl.km() - loc.precisionKm() < best.km() - bestLoc.precisionKm())) {
                    best = cl;
                    bestLoc = loc;
                }
            }
            if (best != null) {
                callsign = pts.get(best.index()).callsign();
            }
        }
        List<String> anchors = new ArrayList<>();
        if (c.linkStrength() != null) {
            anchors.add("identity");
        }
        Double spaceScore = null;
        if (best != null) {
            double reach = p.spaceKm() + bestLoc.precisionKm();
            spaceScore = spaceScore(best.km(), reach, best.approaching());
            if (best.km() <= reach) {
                anchors.add("space");
            }
        }
        if (!methods.isEmpty()) {
            anchors.add("behavior");
        }
        // 时间窗内没有点也没有特征的航迹（例如识别码对应、但这段时间没出现）不列出
        if (anchors.isEmpty() || pts.isEmpty() && fs.isEmpty()) {
            return null;
        }
        boolean counted = anchors.size() >= p.minAnchors();
        Instant segFrom;
        Instant segTo;
        if (best != null) {
            segFrom = max(best.at().minus(SEGMENT_PAD), from);
            segTo = min(best.at().plus(SEGMENT_PAD), to);
        } else {
            segFrom = max(first.minus(SEGMENT_PAD), from);
            segTo = min(last.plus(SEGMENT_PAD), to);
        }
        if (!segTo.isAfter(segFrom)) {
            segTo = segFrom.plusSeconds(60);
        }
        Match m = new Match(c.trackKey(), c.kind(), callsign, counted, anchors, c.linkStrength(), c.entityId(),
                bestLoc == null ? null : bestLoc.entityId(), best == null ? null : round1(best.km()), best == null ? null : best.at(),
                best == null || best.bearingDelta() == null ? null : round1(best.bearingDelta()), best == null ? null : best.approaching(),
                List.copyOf(fs), methods, segFrom, segTo, spaceScore == null ? null : round3(spaceScore), null);
        return withNote(m, bestLoc, first, last, elsewhere);
    }

    private List<TrackService.Point> points(String key, Instant from, Instant to, Instant first, Instant last) {
        Instant f = from;
        Instant t = to;
        if (Duration.between(f, t).compareTo(MAX_POINTS_WINDOW) > 0) {
            Instant mid = first.plus(Duration.between(first, last).dividedBy(2));
            f = max(from, mid.minus(MAX_POINTS_WINDOW.dividedBy(2)));
            t = min(to, f.plus(MAX_POINTS_WINDOW));
        }
        try {
            List<TrackService.Point> out = new ArrayList<>();
            for (Map<String, Object> m : data.trackPoints(key, f, t)) {
                TrackService.Point pt = TrackService.parse(m);
                if (pt != null) {
                    out.add(pt);
                }
            }
            return out;
        } catch (RuntimeException e) {
            log.info("Track {} points unavailable for corroboration: {}", key, e.toString());
            return List.of();
        }
    }

    /** 证据手法中规则集有对应特征的（同一手法只取第一条规则）。 */
    static List<BehaviorRule> mappable(Collection<String> methodTags, List<BehaviorRule> map) {
        Map<String, BehaviorRule> out = new LinkedHashMap<>();
        for (BehaviorRule r : map) {
            if (methodTags.contains(r.methodTag()) && !r.features().isEmpty()) {
                out.putIfAbsent(r.methodTag(), r);
            }
        }
        return List.copyOf(out.values());
    }

    /**
     * 航迹离 (lat, lng) 最近的点。孤立的跳点（与前后两点之间的推算速度都不可能）不参与。
     * "正在靠近"：最近点之前、距离比最近距离大至少 {@link #APPROACH_MIN_KM} 的最后一个点，其航向（没有时用到下一点的方向）
     * 与指向地点的方位差不超过 toleranceDeg。最近点是第一个点时没有靠近过程。
     */
    public static Closest closest(String kind, List<TrackService.Point> raw, double lat, double lng, double toleranceDeg) {
        List<TrackService.Point> pts = despike(kind, raw);
        if (pts.isEmpty()) {
            return null;
        }
        double[] target = {lat, lng};
        double[] d = new double[pts.size()];
        int best = 0;
        for (int i = 0; i < pts.size(); i++) {
            d[i] = TrackSummary.haversine(new double[] {pts.get(i).lat(), pts.get(i).lng()}, target);
            if (d[i] < d[best]) {
                best = i;
            }
        }
        Double delta = null;
        for (int j = best - 1; j >= 0; j--) {
            if (d[j] >= d[best] + APPROACH_MIN_KM) {
                TrackService.Point a = pts.get(j);
                double course = a.headingDeg() != null ? a.headingDeg() : bearing(a.lat(), a.lng(), pts.get(j + 1).lat(), pts.get(j + 1).lng());
                delta = angleDiff(course, bearing(a.lat(), a.lng(), lat, lng));
                break;
            }
        }
        int index = raw.indexOf(pts.get(best));
        return new Closest(index, d[best], pts.get(best).ts(), delta, delta != null && delta <= toleranceDeg);
    }

    /** 去掉孤立的跳点：与前一点、后一点之间的推算速度都不可能。 */
    static List<TrackService.Point> despike(String kind, List<TrackService.Point> pts) {
        List<TrackService.Point> out = new ArrayList<>();
        for (int i = 0; i < pts.size(); i++) {
            boolean jumpPrev = i > 0 && TrackService.jump(kind, pts.get(i - 1), pts.get(i));
            boolean jumpNext = i + 1 < pts.size() && TrackService.jump(kind, pts.get(i), pts.get(i + 1));
            if (!(jumpPrev && jumpNext)) {
                out.add(pts.get(i));
            }
        }
        return out;
    }

    /** 空间分：reach 以内 1，reach 到 2·reach 线性递减到 0；不是正在靠近时最高 0.7。 */
    static double spaceScore(double km, double reach, boolean approaching) {
        double s = km <= reach ? 1 : km >= 2 * reach ? 0 : 1 - (km - reach) / reach;
        return approaching ? s : Math.min(s, NOT_APPROACHING_CAP);
    }

    /** 从 a 指向 b 的初始方位（度，0–360）。 */
    static double bearing(double lat1, double lng1, double lat2, double lng2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(lng2 - lng1);
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return (Math.toDegrees(Math.atan2(y, x)) + 360) % 360;
    }

    /** 两个方向的夹角（0–180，跨 0°/360° 也正确）。 */
    static double angleDiff(double a, double b) {
        double d = Math.abs(((a - b) % 360 + 360) % 360);
        return d > 180 ? 360 - d : d;
    }

    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneOffset.UTC);

    /** 说明，例如"航迹 89634a（ABY313）09:12–09:31 最近距离阿巴斯港 8.4 公里，正在靠近，航向差 12°；特征：低空、绕圈；对应手法：low_level_entry"。 */
    /** elsewhere：有手法对应的特征，但不在关系的地点附近（不算行为锚点）。 */
    private static Match withNote(Match m, Location loc, Instant first, Instant last, boolean elsewhere) {
        StringBuilder b = new StringBuilder("航迹 ").append(label(m));
        if (m.closestKm() != null) {
            b.append(" ").append(HM.format(m.closestAt())).append("Z 最近距离").append(loc == null ? "" : loc.label()).append(" ")
                    .append(m.closestKm()).append(" 公里");
            if (m.bearingDelta() != null) {
                b.append(Boolean.TRUE.equals(m.approaching()) ? "，正在靠近" : "，未朝向该地点").append("，航向差 ")
                        .append(Math.round(m.bearingDelta())).append("°");
            }
        }
        if (!m.features().isEmpty()) {
            b.append("；特征：").append(String.join("、", m.features().stream().map(f -> FEATURE_NAMES.getOrDefault(f, f)).toList()));
        }
        if (!m.methods().isEmpty()) {
            b.append("；对应手法：").append(String.join("、", m.methods()));
        }
        if (elsewhere) {
            b.append("；对应手法的特征不在相关地点附近，不算行为锚点");
        }
        b.append("；锚点：").append(String.join("、", m.anchors().stream().map(a -> "identity".equals(a) && m.linkStrength() != null
                ? "身份（" + ("strong".equals(m.linkStrength()) ? "识别码" : "仅呼号") + "）" : ANCHOR_NAMES.getOrDefault(a, a)).toList()));
        // 先后关系只写进说明，不作要求（第 10 章第 4 项）
        Instant at = m.closestAt() != null ? m.closestAt() : null;
        if (at != null) {
            double h = Duration.between(at, first).toMinutes() / 60.0;
            if (at.isBefore(first)) {
                b.append(String.format("；航迹早于情报 %.1f 小时", h));
            } else if (at.isAfter(last)) {
                b.append(String.format("；情报早于航迹 %.1f 小时", Duration.between(last, at).toMinutes() / 60.0));
            } else {
                b.append("；航迹在情报时间段内");
            }
        }
        if (!m.counted()) {
            b.append("（只有一个锚点，列为弱关联候选，不计分）");
        }
        return new Match(m.trackKey(), m.kind(), m.callsign(), m.counted(), m.anchors(), m.linkStrength(), m.entityId(), m.locationId(),
                m.closestKm(), m.closestAt(), m.bearingDelta(), m.approaching(), m.features(), m.methods(), m.segmentFrom(), m.segmentTo(),
                m.spaceScore(), b.toString());
    }

    static String label(Match m) {
        return m.trackKey() + (m.callsign() == null || m.callsign().isBlank() ? "" : "（" + m.callsign().strip() + "）");
    }

    private static String locName(List<Location> locs, String id) {
        return locs.stream().filter(l -> l.entityId().equals(id)).map(Location::label).findFirst().orElse("");
    }

    private static String precisionNote(List<Location> locs, String id) {
        double p = locs.stream().filter(l -> l.entityId().equals(id)).mapToDouble(Location::precisionKm).findFirst().orElse(0);
        return p > 0 ? String.format(" + 坐标精度 %.1f 公里", p) : "";
    }

    private static Map<String, Object> dim(double score, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("score", round3(score));
        m.put("note", note);
        return m;
    }

    private static double round1(double v) {
        return Math.round(v * 10) / 10.0;
    }

    private static double round3(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    private static Instant max(Instant a, Instant b) {
        return a.isAfter(b) ? a : b;
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    /** 关系涉及的有坐标地点：两端实体中有坐标的。 */
    @SuppressWarnings("unchecked")
    public static List<Location> locations(List<Map<String, Object>> endpoints) {
        List<Location> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Map<String, Object> e : endpoints) {
            if (e != null && e.get("geo") instanceof Map<?, ?> g && g.get("lat") instanceof Number la && g.get("lng") instanceof Number lo
                    && seen.add(String.valueOf(e.get("id")))) {
                double prec = g.get("precision_km") instanceof Number pr ? pr.doubleValue() : DEFAULT_PRECISION_KM;
                out.add(new Location(String.valueOf(e.get("id")), String.valueOf(e.getOrDefault("label", "")), la.doubleValue(),
                        lo.doubleValue(), prec));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    public static List<Endpoint> endpoints(List<Map<String, Object>> endpoints) {
        List<Endpoint> out = new ArrayList<>();
        for (Map<String, Object> e : endpoints) {
            if (e != null && e.get("identifiers") instanceof Map<?, ?> ids && !ids.isEmpty()) {
                out.add(new Endpoint(String.valueOf(e.get("id")), String.valueOf(e.getOrDefault("label", "")), (Map<String, ?>) ids));
            }
        }
        return out;
    }
}
