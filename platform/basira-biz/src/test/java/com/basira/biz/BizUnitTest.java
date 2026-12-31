package com.basira.biz;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.biz.fusion.FusionService;
import com.basira.biz.ontology.Ontology;
import com.basira.biz.report.PdfRenderer;
import com.basira.biz.rule.RuleDef;
import com.basira.biz.watch.Area;
import com.basira.biz.watch.Geo;
import com.basira.sdk.core.error.BasiraException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BizUnitTest {

    /** 评审 Z54：线上和试运行共用的滑动窗口计数。 */
    @Test
    void ruleWindowSlidesAndKeepsAtMostThresholdHits() {
        java.time.Instant t = java.time.Instant.parse("2026-12-01T00:00:00Z");
        java.time.Duration w = java.time.Duration.ofMinutes(10);
        java.util.ArrayDeque<java.time.Instant> q = new java.util.ArrayDeque<>();
        assertThat(com.basira.biz.rule.RuleWindow.add(q, t, w, 3)).isFalse();
        assertThat(com.basira.biz.rule.RuleWindow.add(q, t.plusSeconds(300), w, 3)).isFalse();
        assertThat(com.basira.biz.rule.RuleWindow.add(q, t.plusSeconds(720), w, 3)).isFalse();   // 第一次命中已滑出窗口
        assertThat(com.basira.biz.rule.RuleWindow.add(q, t.plusSeconds(840), w, 3)).isTrue();
        assertThat(q).hasSize(3);
        // 乱序到达的命中按时间插入，仍然只保留最近的 3 个
        assertThat(com.basira.biz.rule.RuleWindow.add(q, t.plusSeconds(780), w, 3)).isTrue();
        assertThat(q).containsExactly(t.plusSeconds(720), t.plusSeconds(780), t.plusSeconds(840));
        // 早于窗口的迟到命中不触发
        assertThat(com.basira.biz.rule.RuleWindow.add(q, t.plusSeconds(60), w, 3)).isFalse();
        // 阈值 1：命中即触发，不保存状态
        java.util.ArrayDeque<java.time.Instant> one = new java.util.ArrayDeque<>();
        assertThat(com.basira.biz.rule.RuleWindow.add(one, t, w, 1)).isTrue();
        assertThat(one).isEmpty();
    }

    @Test
    void reportTimeIsLocalToTheMinuteWithUtcOffset() {
        java.time.Instant t = java.time.Instant.parse("2026-12-17T02:20:40.511828917Z");
        assertThat(com.basira.biz.report.ReportService.displayTime(t, java.time.ZoneId.of("Asia/Shanghai")))
                .isEqualTo("2026-12-17 10:20 (UTC+08:00)");
        assertThat(com.basira.biz.report.ReportService.displayTime(t, java.time.ZoneId.of("Asia/Riyadh")))
                .isEqualTo("2026-12-17 05:20 (UTC+03:00)");
        assertThat(com.basira.biz.report.ReportService.displayTime(t, java.time.ZoneOffset.UTC)).isEqualTo("2026-12-17 02:20 (UTC)");
    }

    @Test
    void ruleWhitelistAndOperators() {
        // 字段、运算符不在白名单
        assertThatThrownBy(() -> RuleDef.parse("content", Map.of("name", "x", "severity", "high",
                "conditions", List.of(Map.of("field", "position", "op", "within_km", "value", Map.of()))))).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> RuleDef.parse("geofence", Map.of("name", "x", "severity", "high",
                "conditions", List.of(Map.of("field", "ground_speed_kt", "op", "regex", "value", "1"))))).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> RuleDef.parse("graph_pattern", Map.of())).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> RuleDef.parse("content", Map.of("name", "x", "severity", "urgent",
                "conditions", List.of(Map.of("field", "text", "op", "contains", "value", "a"))))).isInstanceOf(BasiraException.class);

        RuleDef any = RuleDef.parse("content", Map.of("name", "x", "severity", "low", "match", "any", "conditions", List.of(
                Map.of("field", "language", "op", "in", "value", List.of("AR", "fa")),
                Map.of("field", "text", "op", "contains", "value", "Drone"))));
        assertThat(any.matches(Map.of("language", Set.of("ar"), "text", "nothing"), 100)).isTrue();
        assertThat(any.matches(Map.of("language", Set.of("en"), "text", "a DRONE flew"), 100)).isTrue();
        assertThat(any.matches(Map.of("language", Set.of("en"), "text", "nothing"), 100)).isFalse();
        assertThat(any.suppressionMinutes()).isEqualTo(15);

        RuleDef all = RuleDef.parse("geofence", Map.of("name", "x", "severity", "high", "conditions", List.of(
                Map.of("field", "position", "op", "within_polygon", "value", List.of(List.of(55, 25), List.of(56, 25), List.of(56, 26), List.of(55, 26))),
                Map.of("field", "ground_speed_kt", "op", "lt", "value", 100),
                Map.of("field", "track_kind", "op", "ne", "value", "SEA"))));
        assertThat(all.matches(Map.of("position", List.of(new double[] {25.5, 55.5}), "ground_speed_kt", 80.0, "track_kind", "AIR"), 100)).isTrue();
        assertThat(all.matches(Map.of("position", List.of(new double[] {25.5, 57.5}), "ground_speed_kt", 80.0, "track_kind", "AIR"), 100)).isFalse();
        assertThat(all.matches(Map.of("position", List.of(new double[] {25.5, 55.5}), "ground_speed_kt", 120.0, "track_kind", "AIR"), 100)).isFalse();
        assertThat(all.matches(Map.of("position", List.of(new double[] {25.5, 55.5}), "ground_speed_kt", 80.0, "track_kind", "sea"), 100)).isFalse();
        // 缺少事实 → 不满足
        assertThat(all.matches(Map.of("position", List.of(new double[] {25.5, 55.5})), 100)).isFalse();
    }

    @Test
    void regexTimeoutProtection() {
        RuleDef r = RuleDef.parse("content", Map.of("name", "x", "severity", "low", "conditions",
                List.of(Map.of("field", "text", "op", "regex", "value", "(a+)+$"))));
        String evil = "a".repeat(40) + "!";
        long t = System.nanoTime();
        assertThat(r.matches(Map.of("text", evil), 50)).isFalse();
        assertThat((System.nanoTime() - t) / 1_000_000).isLessThan(2000);
        assertThat(r.matches(Map.of("text", "aaa"), 50)).isTrue();
        assertThatThrownBy(() -> RuleDef.parse("content", Map.of("name", "x", "severity", "low", "conditions",
                List.of(Map.of("field", "text", "op", "regex", "value", "(unclosed"))))).isInstanceOf(BasiraException.class);
    }

    @Test
    void geometry() {
        assertThat(Geo.km(25.2532, 55.3654, 24.4539, 54.3773)).isBetween(130.0, 135.0);
        Area c = Area.parse(Map.of("center", Map.of("lat", 25.0, "lng", 55.0), "radius_km", 10), "a");
        assertThat(c.contains(25.05, 55.05)).isTrue();
        assertThat(c.contains(25.5, 55.0)).isFalse();
        assertThatThrownBy(() -> Area.parse(Map.of("polygon", List.of(List.of(1, 2), List.of(2, 3))), "a")).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> Area.parse(Map.of("center", Map.of("lat", 95, "lng", 0), "radius_km", 1), "a")).isInstanceOf(BasiraException.class);
    }

    @Test
    void ontologyHierarchyAndRelations() {
        Ontology o = new Ontology(1, Map.of(
                "entity_types", List.of(
                        Map.of("code", "platform", "abstract", true, "properties", List.of(Map.of("code", "callsign", "strong_identifier", true))),
                        Map.of("code", "vessel", "parent", "platform", "aliases", List.of("ship", "Boat"),
                                "properties", List.of(Map.of("code", "mmsi", "strong_identifier", true), Map.of("code", "flag"))),
                        Map.of("code", "warship", "parent", "vessel"),
                        Map.of("code", "person")),
                "relation_types", List.of(
                        Map.of("code", "subordinate_of", "inverse_code", "commands"),
                        Map.of("code", "communicates_with", "symmetric", true))));
        assertThat(o.normalizeType("BOAT")).isEqualTo("vessel");
        assertThat(o.normalizeType("tank")).isNull();
        assertThat(o.compatible("warship", "platform")).isTrue();
        assertThat(o.compatible("vessel", "warship")).isTrue();
        assertThat(o.compatible("vessel", "person")).isFalse();
        assertThat(o.strongIdentifiers("warship")).containsExactlyInAnyOrder("mmsi", "callsign");
        assertThat(o.forward("commands")).containsExactly("subordinate_of", true);
        assertThat(o.forward("subordinate_of")).containsExactly("subordinate_of", false);
        assertThat(o.forward("unknown")).isNull();
        assertThat(o.symmetric("communicates_with")).isTrue();
    }

    @Test
    void pdfWithoutFontReplacesUnsupportedCharacters() {
        byte[] pdf = new PdfRenderer(List.of()).render("SECRET", List.of(
                Map.of("style", "title", "text", "研判报告 Report"),
                Map.of("style", "text", "text", "x".repeat(5000))));
        assertThat(new String(pdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
        assertThat(pdf.length).isGreaterThan(1000);
    }

    @Test
    void ontologyRelationEndpointsAndFusionHelpers() {
        Ontology o = new Ontology(1, Map.of(
                "entity_types", List.of(Map.of("code", "platform"), Map.of("code", "vessel", "parent", "platform"), Map.of("code", "person"),
                        Map.of("code", "organization"), Map.of("code", "location")),
                "relation_types", List.of(
                        Map.of("code", "located_at", "subject_types", List.of("platform", "person"), "object_types", List.of("location")),
                        Map.of("code", "communicates_with", "subject_types", List.of("person"), "object_types", List.of("platform"), "symmetric", true),
                        Map.of("code", "old", "disabled", true))));
        assertThat(o.allows("located_at", "vessel", "location")).isTrue();      // 子类型满足
        assertThat(o.allows("located_at", "location", "location")).isFalse();
        assertThat(o.allows("communicates_with", "vessel", "person")).isTrue();  // 对称关系反向也可
        assertThat(o.allows("old", "person", "person")).isFalse();               // 停用
        assertThat(o.allows("unknown", "person", "person")).isFalse();

        assertThat(FusionService.digest(Map.of("a", 1))).hasSize(16).isEqualTo(FusionService.digest(Map.of("a", 1)));
        assertThat(FusionService.digest(Map.of("a", 1))).isNotEqualTo(FusionService.digest(Map.of("a", 2)));
        String para = "x".repeat(400) + " Sea Star " + "y".repeat(400);
        assertThat(FusionService.around(para, "sea star")).contains("Sea Star").startsWith("…").endsWith("…").hasSizeLessThan(260);
        assertThat(FusionService.around("short text", "zzz")).isEqualTo("short text");
    }
    @Test
    void syndicatedCopiesCountAsOneIndependentAsset() {
        java.util.function.Function<Object[], Map<String, Object>> ev = a -> {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("asset_id", a[0]);
            m.put("source_family", a[1]);
            m.put("snippet", a[3]);
            m.put("asset", Map.of("title", a[2]));
            return m;
        };
        String head = "Ukraine hits Russia's TANECO oil refinery with drones";
        var r = com.basira.biz.corroboration.Corroborator.syndication(List.of(
                // 同一标题被两个素材抓到（标点、大小写不同）→ 一份
                ev.apply(new Object[] {"AST-1", "osint", head, "Drones struck the TANECO refinery overnight."}),
                ev.apply(new Object[] {"AST-2", "osint", "UKRAINE hits Russia’s TANECO oil refinery — with drones!", "Another wording here."}),
                // 标题不同，但证据原文相同 → 与 AST-1 同一份
                ev.apply(new Object[] {"AST-3", "osint", "Refinery attack reported", "Drones struck the TANECO refinery overnight"}),
                // 独立报道
                ev.apply(new Object[] {"AST-4", "osint", "Pacific fleet missile drills begin", "The fleet started missile drills."}),
                // 原文相同但在另一个信源族：不合并
                ev.apply(new Object[] {"AST-5", "sigint", "intercept 7", "Drones struck the TANECO refinery overnight."}),
                // 太短的标题不参与比较
                ev.apply(new Object[] {"AST-6", "osint", "Update", "short"}),
                ev.apply(new Object[] {"AST-7", "osint", "Update", "brief"})));
        assertThat(r.independent()).isEqualTo(5);
        assertThat(r.merged()).containsExactly("AST-2、AST-3 → AST-1");
        assertThat(com.basira.biz.corroboration.Corroborator.syndication(List.of()).independent()).isZero();
    }

    @Test
    void trackIdentityChecks() {
        // 有效呼号：占位值、地址本身、重复字符、带连字符的注册号都不算
        assertThat(com.basira.biz.track.TrackIdentity.callsign(" qtr816 ", "06a38d")).isEqualTo("QTR816");
        for (String bad : List.of("06A38D", "MIL-UNKN", "AAAAAAA", "@@@@@@@@", ".A6-CJE", "UNKNOWN", "X")) {
            assertThat(com.basira.biz.track.TrackIdentity.callsign(bad, "06a38d")).as(bad).isNull();
        }
        assertThat(com.basira.biz.track.TrackIdentity.regCountry("AIR", "06a38d")).isEqualTo("QA");
        assertThat(com.basira.biz.track.TrackIdentity.regCountry("AIR", "730123")).isEqualTo("IR");
        assertThat(com.basira.biz.track.TrackIdentity.regCountry("AIR", "c80000")).isEqualTo("NZ");
        assertThat(com.basira.biz.track.TrackIdentity.regCountry("AIR", "fff000")).isNull();
        assertThat(com.basira.biz.track.TrackIdentity.regCountry("VESSEL", "422000000")).isNull();
        assertThat(com.basira.biz.track.TrackIdentity.operatorCountry("AIR", "ETD446")).isEqualTo("AE");
        assertThat(com.basira.biz.track.TrackIdentity.operatorCountry("AIR", "G9258")).isNull();
        // 无效地址
        assertThat(com.basira.biz.track.TrackIdentity.addressInvalid("AIR", "000001")).isTrue();
        assertThat(com.basira.biz.track.TrackIdentity.addressInvalid("AIR", "ffffff")).isTrue();
        assertThat(com.basira.biz.track.TrackIdentity.addressInvalid("AIR", "~a1b2c3")).isFalse();
        assertThat(com.basira.biz.track.TrackIdentity.addressInvalid("AIR", "896740")).isFalse();
        assertThat(com.basira.biz.track.TrackIdentity.addressInvalid("VESSEL", "422123456")).isFalse();
        for (String bad : List.of("123456789", "111111111", "970123456", "002123456", "12345")) {
            assertThat(com.basira.biz.track.TrackIdentity.addressInvalid("VESSEL", bad)).as(bad).isTrue();
        }

        java.time.Instant t0 = java.time.Instant.parse("2026-12-28T00:00:00Z");
        var last = new com.basira.biz.track.TrackIdentity.LastCallsign("ABT845", t0);
        // 同一航班号换写法、纠正笔误：不算变化
        Map<String, Object> f = new java.util.HashMap<>();
        com.basira.biz.track.TrackIdentity.apply(f, "AIR", "896740", "ABY845", 11000, t0.plusSeconds(300), last);
        assertThat(f.get("callsign_changed")).isEqualTo(false);
        com.basira.biz.track.TrackIdentity.apply(f, "AIR", "896558", "ABY258", 19000, t0.plusSeconds(300),
                new com.basira.biz.track.TrackIdentity.LastCallsign("G9258", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(false);
        // 航班号变化：算；超过 30 分钟、或在 1000 英尺以下：不算
        var r = com.basira.biz.track.TrackIdentity.apply(f, "AIR", "89660b", "FDB9002", 1700, t0.plusSeconds(300),
                new com.basira.biz.track.TrackIdentity.LastCallsign("FDB9001", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(true);
        assertThat(f.get("identity_mismatch")).isEqualTo(true);
        assertThat(f.get("prev_callsign")).isEqualTo("FDB9001");
        assertThat(r.callsign()).isEqualTo("FDB9002");
        assertThat(com.basira.biz.track.TrackIdentity.evidence(f)).containsEntry("reasons", List.of("callsign_changed"));
        f.clear();
        com.basira.biz.track.TrackIdentity.apply(f, "AIR", "89660b", "FDB9002", 1700, t0.plusSeconds(31 * 60),
                new com.basira.biz.track.TrackIdentity.LastCallsign("FDB9001", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(false);
        com.basira.biz.track.TrackIdentity.apply(f, "AIR", "89660b", "FDB9002", 800, t0.plusSeconds(300),
                new com.basira.biz.track.TrackIdentity.LastCallsign("FDB9001", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(false);
        // 占位呼号不覆盖上一个有效呼号
        var kept = com.basira.biz.track.TrackIdentity.apply(f, "AIR", "89660b", "89660B", 9000, t0.plusSeconds(60), last);
        assertThat(kept).isSameAs(last);
        // 注册国与运营国不同（租机）
        f.clear();
        com.basira.biz.track.TrackIdentity.apply(f, "AIR", "346195", "ETD446", 30000, t0, null);
        assertThat(f).containsEntry("reg_country", "ES").containsEntry("operator_country", "AE")
                .containsEntry("country_mismatch", true).containsEntry("identity_mismatch", true);
        f.clear();
        com.basira.biz.track.TrackIdentity.apply(f, "AIR", "89653a", "ETD446", 30000, t0, null);
        assertThat(f).containsEntry("country_mismatch", false).containsEntry("identity_mismatch", false);
        assertThat(com.basira.biz.track.TrackIdentity.evidence(f)).isNull();
        // 船名变化（船舶不看高度）
        f.clear();
        com.basira.biz.track.TrackIdentity.apply(f, "VESSEL", "422123456", "SEA STAR", null, t0.plusSeconds(60),
                new com.basira.biz.track.TrackIdentity.LastCallsign("OCEANLION", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(true);
        // 船名较长、含空格：合并空格后比较；只是空格或标点不同不算变化
        assertThat(com.basira.biz.track.TrackIdentity.callsign("VESSEL", " port  bandit@@ ", "258005680")).isEqualTo("PORT BANDIT");
        f.clear();
        com.basira.biz.track.TrackIdentity.apply(f, "VESSEL", "258005680", "PORT  BANDIT", null, t0.plusSeconds(60),
                new com.basira.biz.track.TrackIdentity.LastCallsign("PORT BANDIT", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(false);
        com.basira.biz.track.TrackIdentity.apply(f, "VESSEL", "257058120", "ERVIK IV", null, t0.plusSeconds(60),
                new com.basira.biz.track.TrackIdentity.LastCallsign("ERVIKIV", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(false);
        com.basira.biz.track.TrackIdentity.apply(f, "VESSEL", "258005680", "NORTHERN STAR TRADER", null, t0.plusSeconds(60),
                new com.basira.biz.track.TrackIdentity.LastCallsign("PORT BANDIT", t0));
        assertThat(f.get("callsign_changed")).isEqualTo(true);
    }

    @Test
    void briefObjectsKeepPinnedAndSeedsAndCapRelationsByStrength() {
        List<Map<String, Object>> edges = new java.util.ArrayList<>();
        Map<String, String> strength = new java.util.HashMap<>();
        Set<String> nodes = new java.util.LinkedHashSet<>(List.of("E0"));
        for (int i = 1; i <= 70; i++) {
            edges.add(Map.of("id", "R" + i, "source_entity_id", i <= 5 ? "E0" : "X" + i, "target_entity_id", "Y" + i));
            nodes.add(i <= 5 ? "E0" : "X" + i);
            nodes.add("Y" + i);
        }
        strength.put("R70", "strong");
        strength.put("R69", "weak");
        var picked = com.basira.biz.fusionsession.BriefObjects.pick(Set.of("E0"),
                List.of(Map.of("type", "relation", "id", "R50"), Map.of("type", "entity", "id", "Z1")), edges, strength, nodes);
        List<String> relations = picked.objects().stream().filter(o -> "relation".equals(o.get("type"))).map(o -> (String) o.get("id")).toList();
        List<String> entities = picked.objects().stream().filter(o -> "entity".equals(o.get("type"))).map(o -> (String) o.get("id")).toList();
        // 钉选的在前，其次与种子相连的（R1–R5），再按印证强度（R70 strong 在 R69 weak 之前）
        assertThat(relations).hasSize(60).startsWith("R50", "R1", "R2", "R3", "R4", "R5", "R70", "R69");
        assertThat(picked.droppedRelations()).isEqualTo(10);
        // 合计不超过 80：60 条关系之后实体只剩 20 个名额
        assertThat(entities).hasSize(20).startsWith("E0", "Z1");
        assertThat(picked.objects()).hasSize(80);
        assertThat(picked.objects().get(0)).containsEntry("focus", true);
        assertThat(picked.droppedEntities()).isGreaterThan(0);
    }

    /** 航迹参与印证的几何和参数（设计第 7 章单元测试）：航向差跨 0°/360°、靠近判断、跳点、阈值加精度、手法全部/任一满足。 */
    @Test
    @SuppressWarnings("unchecked")
    void trackCorroborationGeometry() {
        var tc = com.basira.biz.corroboration.TrackCorroboration.class;
        org.assertj.core.api.Assertions.assertThat(invoke(tc, "angleDiff", 350.0, 10.0)).isEqualTo(20.0);
        org.assertj.core.api.Assertions.assertThat(invoke(tc, "angleDiff", 10.0, 350.0)).isEqualTo(20.0);
        org.assertj.core.api.Assertions.assertThat(invoke(tc, "angleDiff", 90.0, 270.0)).isEqualTo(180.0);
        org.assertj.core.api.Assertions.assertThat((double) invoke(tc, "bearing", 22.0, 59.8, 23.0, 59.8)).isCloseTo(0.0, org.assertj.core.data.Offset.offset(0.5));
        org.assertj.core.api.Assertions.assertThat((double) invoke(tc, "bearing", 22.0, 59.8, 22.0, 60.8)).isCloseTo(90.0, org.assertj.core.data.Offset.offset(0.5));
        // 阈值以内 1，两倍阈值处 0，中间线性；不是正在靠近时最高 0.7
        org.assertj.core.api.Assertions.assertThat(invoke(tc, "spaceScore", 10.0, 31.0, true)).isEqualTo(1.0);
        org.assertj.core.api.Assertions.assertThat((double) invoke(tc, "spaceScore", 46.5, 31.0, true)).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-9));
        org.assertj.core.api.Assertions.assertThat(invoke(tc, "spaceScore", 62.0, 31.0, true)).isEqualTo(0.0);
        org.assertj.core.api.Assertions.assertThat(invoke(tc, "spaceScore", 10.0, 31.0, false)).isEqualTo(0.7);

        java.util.function.BiFunction<String, double[], com.basira.biz.track.TrackService.Point> pt = (ts, ll) ->
                new com.basira.biz.track.TrackService.Point(Instant.parse(ts), ll[0], ll[1], 3000, 300.0, ll.length > 2 ? ll[2] : null,
                        null, null, null, false);
        // 从南向北飞近 (23.0, 60.0)，中间一个跳点
        var approach = List.of(pt.apply("2026-12-28T09:00:00Z", new double[] {22.0, 60.0, 0}),
                pt.apply("2026-12-28T09:05:00Z", new double[] {40.0, 10.0}),
                pt.apply("2026-12-28T09:10:00Z", new double[] {22.5, 60.0, 0}),
                pt.apply("2026-12-28T09:15:00Z", new double[] {22.95, 60.0, 0}));
        var c = com.basira.biz.corroboration.TrackCorroboration.closest("AIR", approach, 23.0, 60.0, 45);
        org.assertj.core.api.Assertions.assertThat(c.index()).isEqualTo(3);
        org.assertj.core.api.Assertions.assertThat(c.km()).isCloseTo(5.6, org.assertj.core.data.Offset.offset(0.2));
        org.assertj.core.api.Assertions.assertThat(c.approaching()).isTrue();
        // 离开：最近点是第一个点，没有靠近过程
        var away = List.of(pt.apply("2026-12-28T09:00:00Z", new double[] {22.95, 60.0, 180}),
                pt.apply("2026-12-28T09:10:00Z", new double[] {22.5, 60.0, 180}));
        var c2 = com.basira.biz.corroboration.TrackCorroboration.closest("AIR", away, 23.0, 60.0, 45);
        org.assertj.core.api.Assertions.assertThat(c2.index()).isZero();
        org.assertj.core.api.Assertions.assertThat(c2.approaching()).isFalse();
        org.assertj.core.api.Assertions.assertThat(c2.bearingDelta()).isNull();
        // 侧向飞过：航向与指向地点的方位差大于容差
        var cross = List.of(pt.apply("2026-12-28T09:00:00Z", new double[] {22.9, 59.0, 90}),
                pt.apply("2026-12-28T09:10:00Z", new double[] {22.9, 60.0, 90}));
        org.assertj.core.api.Assertions.assertThat(com.basira.biz.corroboration.TrackCorroboration.closest("AIR", cross, 24.5, 60.0, 45)
                .approaching()).isFalse();

        // 手法：全部满足、任一满足；规则集里没有对应的手法不计
        var all = new com.basira.biz.corroboration.TrackCorroboration.BehaviorRule("x", List.of("loiter", "low_altitude"), false);
        var any = new com.basira.biz.corroboration.TrackCorroboration.BehaviorRule("identity_spoof", List.of("identity_mismatch", "callsign_change"), true);
        org.assertj.core.api.Assertions.assertThat((boolean) invoke(all, "satisfiedBy", java.util.Set.of("loiter"))).isFalse();
        org.assertj.core.api.Assertions.assertThat((boolean) invoke(all, "satisfiedBy", java.util.Set.of("loiter", "low_altitude"))).isTrue();
        org.assertj.core.api.Assertions.assertThat((boolean) invoke(any, "satisfiedBy", java.util.Set.of("callsign_change"))).isTrue();
        @SuppressWarnings("unchecked")
        List<Object> mapped = (List<Object>) invoke(tc, "mappable", List.of("identity_spoof", "route_deviation"), List.of(all, any));
        org.assertj.core.api.Assertions.assertThat(mapped).containsExactly(any);

        // 旧规则集没有新参数：按默认值；校验范围
        Map<String, Object> old = new java.util.LinkedHashMap<>(com.basira.biz.corroboration.Corroborator.DEFAULT);
        old.remove("vector_tolerance_deg");
        old.remove("track_min_anchors");
        Map<String, Object> v = com.basira.biz.corroboration.Corroborator.validate(old);
        org.assertj.core.api.Assertions.assertThat(v).containsEntry("vector_tolerance_deg", 45).containsEntry("track_min_anchors", 2)
                .containsEntry("track_max_candidates", 20);
        old.put("track_min_anchors", 1);
        assertThatThrownBy(() -> com.basira.biz.corroboration.Corroborator.validate(old)).isNotNull();
    }

    private static Object invoke(Object target, String name, Object... args) {
        try {
            Class<?> c = target instanceof Class<?> k ? k : target.getClass();
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == args.length) {
                    m.setAccessible(true);
                    return m.invoke(target instanceof Class<?> ? null : target, args);
                }
            }
            throw new IllegalArgumentException(name);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 手法 → 航迹特征的默认对应（设计 10.2）通过校验；重复手法、空特征、未知 match 被拒绝。 */
    @Test
    @SuppressWarnings("unchecked")
    void behaviorMapDefaultsValidateAndRejectBadEntries() {
        Map<String, Object> ok = com.basira.biz.corroboration.Corroborator.validate(com.basira.biz.corroboration.Corroborator.DEFAULT);
        List<Map<String, Object>> bm = (List<Map<String, Object>>) ok.get("behavior_map");
        org.assertj.core.api.Assertions.assertThat(bm).hasSize(9);
        org.assertj.core.api.Assertions.assertThat(bm).filteredOn(m -> "identity_spoof".equals(m.get("method_tag")))
                .singleElement().satisfies(m -> org.assertj.core.api.Assertions.assertThat(m.get("match")).isEqualTo("any"));
        for (Map<String, Object> bad : List.of(
                Map.of("method_tag", "loiter", "track_features", List.of()),
                Map.of("method_tag", "loiter", "track_features", List.of("loiter"), "match", "some"))) {
            Map<String, Object> cfg = new java.util.LinkedHashMap<>(com.basira.biz.corroboration.Corroborator.DEFAULT);
            cfg.put("behavior_map", List.of(bad));
            assertThatThrownBy(() -> com.basira.biz.corroboration.Corroborator.validate(cfg)).isNotNull();
        }
        Map<String, Object> dup = new java.util.LinkedHashMap<>(com.basira.biz.corroboration.Corroborator.DEFAULT);
        dup.put("behavior_map", List.of(Map.of("method_tag", "loiter", "track_features", List.of("loiter")),
                Map.of("method_tag", "loiter", "track_features", List.of("loiter"))));
        assertThatThrownBy(() -> com.basira.biz.corroboration.Corroborator.validate(dup)).isNotNull();
    }

    @Test
    void trackLinksMapEntitiesAndTracks() {
        // 实体 → 航迹（强对应）
        assertThat(com.basira.biz.track.TrackLinks.strongOf(Map.of("icao24", "89634A")).trackKey()).isEqualTo("89634a");
        assertThat(com.basira.biz.track.TrackLinks.strongOf(Map.of("mmsi", "422333444")).kind()).isEqualTo("VESSEL");
        assertThat(com.basira.biz.track.TrackLinks.strongOf(Map.of("icao24", "000001", "callsign", "ZABEEL 03")).trackKey())
                .isEqualTo("000001zabeel03");
        assertThat(com.basira.biz.track.TrackLinks.strongOf(Map.of("icao24", "000001"))).isNull();
        assertThat(com.basira.biz.track.TrackLinks.strongOf(Map.of("icao24", "000001", "callsign", "AAAAAAA"))).isNull();
        assertThat(com.basira.biz.track.TrackLinks.strongOf(Map.of("callsign", "ABY313"))).isNull();
        // 航迹 → 匹配键
        assertThat(com.basira.biz.track.TrackLinks.resolveKeys("89634a", "AIR", "ABY313"))
                .containsExactly("id:icao24:89634A", "id:callsign:ABY313");
        assertThat(com.basira.biz.track.TrackLinks.resolveKeys("000001zabeel03", "AIR", null)).containsExactly("id:callsign:ZABEEL03");
        assertThat(com.basira.biz.track.TrackLinks.resolveKeys("422333444", "VESSEL", "X")).containsExactly("id:mmsi:422333444");
        // 强弱核对：占位地址要地址加呼号；只有呼号相同为弱
        assertThat(com.basira.biz.track.TrackLinks.strength("000001zabeel03", "AIR", null, Map.of("icao24", "000001", "callsign", "ZABEEL03")))
                .isEqualTo("strong");
        assertThat(com.basira.biz.track.TrackLinks.strength("000001zabeel03", "AIR", null, Map.of("callsign", "ZABEEL03"))).isEqualTo("weak");
        assertThat(com.basira.biz.track.TrackLinks.strength("000002zabeel03", "AIR", null, Map.of("icao24", "000001", "callsign", "ZABEEL03")))
                .isEqualTo("weak");
        assertThat(com.basira.biz.track.TrackLinks.strength("89634a", "AIR", "ABY313", Map.of("icao24", "89634a"))).isEqualTo("strong");
        assertThat(com.basira.biz.track.TrackLinks.strength("89634a", "AIR", "ABY313", Map.of("icao24", "896349"))).isNull();
        assertThat(com.basira.biz.track.TrackLinks.strength("422333444", "VESSEL", null, Map.of("icao24", "422333"))).isNull();
    }

    @Test
    void trackFeaturesDetectLoiterGapsDescentAndSquawk() {
        java.time.Instant t0 = java.time.Instant.parse("2026-12-29T02:00:00Z");
        // 绕圈：每分钟转 40°，半径约 10 公里，11 分钟累计 440°
        com.basira.biz.track.TrackFeatures.Turn turn = null;
        com.basira.biz.track.TrackService.Point prev = null;
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (int i = 0; i <= 11; i++) {
            double a = Math.toRadians(i * 40);
            var p = new com.basira.biz.track.TrackService.Point(t0.plusSeconds(60L * i), 24.7 + 0.09 * Math.cos(a), 55.2 + 0.1 * Math.sin(a),
                    23000, 360.0, (i * 40.0 + 90) % 360, "ZABEEL03", null, null, true);
            var d = com.basira.biz.track.TrackFeatures.detect("AIR", p, prev, Map.of(), turn);
            turn = d.turn();
            seen.addAll(d.features().keySet());
            prev = p;
        }
        assertThat(seen).contains("loiter");
        // 直线飞行：航向抖动不累计成绕圈
        turn = null;
        prev = null;
        seen.clear();
        for (int i = 0; i <= 30; i++) {
            var p = new com.basira.biz.track.TrackService.Point(t0.plusSeconds(60L * i), 24.0 + 0.1 * i, 55.0, 30000, 450.0,
                    i % 2 == 0 ? 2.0 : 358.0, "ABY313", null, null, true);
            var d = com.basira.biz.track.TrackFeatures.detect("AIR", p, prev, Map.of(), turn);
            turn = d.turn();
            seen.addAll(d.features().keySet());
            prev = p;
        }
        assertThat(seen).doesNotContain("loiter");
        // 紧急应答码、急速下降、低空
        var a = new com.basira.biz.track.TrackService.Point(t0, 25, 55, 20000, 400.0, 90.0, "X1", "7700", null, true);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", a, null, Map.of("climb_fpm", -8000.0), null).features())
                .containsKeys("emergency_squawk", "rapid_descent");
        var low = new com.basira.biz.track.TrackService.Point(t0, 25, 55, 1500, 250.0, 90.0, "X1", null, null, true);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", low, null, Map.of(), null).features()).containsKey("low_altitude");
        var taxi = new com.basira.biz.track.TrackService.Point(t0, 25, 55, 0, 15.0, 90.0, "X1", null, null, true);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", taxi, null, Map.of(), null).features()).isEmpty();
        // 信号中断：20 分钟后在 150 公里外出现；原地恢复不算
        var before = new com.basira.biz.track.TrackService.Point(t0, 25, 55, 20000, 400.0, 90.0, "X1", null, null, true);
        var after = new com.basira.biz.track.TrackService.Point(t0.plusSeconds(1200), 25, 56.5, 20000, 400.0, 90.0, "X1", null, null, true);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", after, before, Map.of("gap_minutes", 20.0), null).features())
                .containsKey("transponder_gap");
        var same = new com.basira.biz.track.TrackService.Point(t0.plusSeconds(1200), 25.01, 55.01, 20000, 400.0, 90.0, "X1", null, null, true);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", same, before, Map.of("gap_minutes", 20.0), null).features())
                .doesNotContainKey("transponder_gap");
        // 态势全球航迹（不入库、采样稀疏）：不判断信号中断
        var sparse = new com.basira.biz.track.TrackService.Point(t0.plusSeconds(1200), 25, 56.5, 20000, 400.0, 90.0, "X1", null, null, false);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", sparse, before, Map.of("gap_minutes", 20.0), null).features())
                .doesNotContainKey("transponder_gap");
        // 落地后再起飞、几小时后又回到采集范围：不算信号中断
        var landed = new com.basira.biz.track.TrackService.Point(t0, 25, 55, 1200, 140.0, 90.0, "X1", null, null, true);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", after, landed, Map.of("gap_minutes", 20.0), null).features())
                .doesNotContainKey("transponder_gap");
        var hoursLater = new com.basira.biz.track.TrackService.Point(t0.plusSeconds(5 * 3600), 25, 56.5, 20000, 400.0, 90.0, "X1", null, null, true);
        assertThat(com.basira.biz.track.TrackFeatures.detect("AIR", hoursLater, before, Map.of("gap_minutes", 300.0), null).features())
                .doesNotContainKey("transponder_gap");
        // 锚泊的船随水流打转：不算绕圈
        turn = null;
        prev = null;
        seen.clear();
        for (int i = 0; i <= 20; i++) {
            var p = new com.basira.biz.track.TrackService.Point(t0.plusSeconds(60L * i), 26.0, 56.0, null, 0.3, (i * 40.0) % 360, null, null,
                    null, true);
            var d = com.basira.biz.track.TrackFeatures.detect("VESSEL", p, prev, Map.of(), turn);
            turn = d.turn();
            seen.addAll(d.features().keySet());
            prev = p;
        }
        assertThat(seen).doesNotContain("loiter");
    }

    @Test
    void trackSummarySkipsPositionJumpsInTheDistance() {
        // 迪拜 → 62 秒后到釜山 → 再回迪拜：两次跳点不计入航程
        var pts = List.<Map<String, Object>>of(
                Map.of("ts", "2026-12-29T00:10:28Z", "lat", 24.74021, "lng", 55.17697),
                Map.of("ts", "2026-12-29T00:11:30Z", "lat", 35.08838, "lng", 128.6883),
                Map.of("ts", "2026-12-29T00:12:34Z", "lat", 35.06426, "lng", 128.70483),
                Map.of("ts", "2026-12-29T00:15:28Z", "lat", 24.83119, "lng", 55.34154));
        Map<String, Object> m = com.basira.biz.fusionsession.TrackSummary.of(pts);
        assertThat(m.get("position_jumps")).isEqualTo(2);
        assertThat((double) m.get("distance_km")).isLessThan(5);
    }

    @org.junit.jupiter.api.Test
    void trackSummaryCountsDistanceExtremesAndCallsigns() {
        var pts = List.<Map<String, Object>>of(
                Map.of("ts", "2026-12-28T00:00:00Z", "lat", 0.0, "lng", 0.0, "altitude_ft", 1000, "speed_kt", 200.0, "callsign", "ABC1"),
                Map.of("ts", "2026-12-28T00:10:00Z", "lat", 0.0, "lng", 1.0, "altitude_ft", 30000, "speed_kt", 450.5, "callsign", "ABC1"),
                Map.of("ts", "2026-12-28T00:20:00Z", "lat", 200.0, "lng", 1.0),
                Map.of("ts", "2026-12-28T00:30:00Z", "lat", 1.0, "lng", 1.0, "callsign", "XYZ9"));
        Map<String, Object> m = com.basira.biz.fusionsession.TrackSummary.of(pts);
        assertThat(m.get("points")).isEqualTo(3);
        assertThat(m.get("first_at")).isEqualTo("2026-12-28T00:00:00Z");
        assertThat(m.get("last")).isEqualTo(Map.of("lat", 1.0, "lng", 1.0));
        assertThat((double) m.get("distance_km")).isBetween(222.0, 223.0);
        assertThat(m.get("altitude_ft_max")).isEqualTo(30000);
        assertThat(m.get("altitude_ft_min")).isEqualTo(1000);
        assertThat(m.get("speed_kt_max")).isEqualTo(450.5);
        assertThat(m.get("callsigns")).isEqualTo(List.of("ABC1", "XYZ9"));
        assertThat(m.get("bbox")).isEqualTo(List.of(0.0, 0.0, 1.0, 1.0));
        // 首点 (0,0) → 末点 (1,1)：东北
        assertThat(m.get("overall_direction")).isEqualTo("NE");
        assertThat((int) m.get("overall_bearing_deg")).isBetween(44, 46);
        // 实测例子：(24.72, 57.19) → (26.04, 55.71) 为西北
        assertThat(com.basira.biz.fusionsession.TrackSummary.of(List.of(Map.of("ts", "a", "lat", 24.72, "lng", 57.19),
                Map.of("ts", "b", "lat", 26.04, "lng", 55.71))).get("overall_direction")).isEqualTo("NW");
        assertThat(com.basira.biz.fusionsession.TrackSummary.of(List.of())).isEqualTo(Map.of("points", 0));
    }
}
