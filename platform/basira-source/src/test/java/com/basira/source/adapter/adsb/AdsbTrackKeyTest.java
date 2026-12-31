package com.basira.source.adapter.adsb;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class AdsbTrackKeyTest {

    @Test
    void placeholderAddressesAreSplitByCallsign() throws Exception {
        assertThat(AdsbAdapter.trackKey("000001", "ZABEEL03")).isEqualTo("000001zabeel03");
        assertThat(AdsbAdapter.trackKey("FFFFFF", "AB12")).isEqualTo("ffffffab12");
        assertThat(AdsbAdapter.trackKey("000001", null)).isEqualTo("000001");
        // 正常地址不受影响
        assertThat(AdsbAdapter.trackKey("896386", "ABY313")).isEqualTo("896386");
        assertThat(AdsbAdapter.trackKey("000010", "X1")).isEqualTo("000010");
        // 占位呼号、纯数字呼号不拼进航迹键
        assertThat(AdsbAdapter.trackKey("000001", "AAAAAAA")).isEqualTo("000001");
        assertThat(AdsbAdapter.trackKey("000001", "34373012")).isEqualTo("000001");
        // 两架飞机用同一个占位地址：合并时都保留；正常地址仍按地址去重
        var root = new ObjectMapper().readTree("""
                {"military_flights": [{"icao24": "000001", "callsign": "ZABEEL03", "lat": 24.7, "lng": 55.2},
                                      {"icao24": "000001", "callsign": "PUSAN1", "lat": 35.1, "lng": 128.7},
                                      {"icao24": "896386", "callsign": "ABY313", "lat": 25, "lng": 55}],
                 "commercial_flights": [{"icao24": "896386", "callsign": "ABY313", "lat": 25, "lng": 55}]}""");
        assertThat(AdsbAdapter.feedFlights(root)).hasSize(3);
    }

    @Test
    void placeholderCallsignPointsJoinTheReachableTrack() {
        AdsbAdapter a = new AdsbAdapter();
        java.time.Instant t = java.time.Instant.parse("2026-12-29T02:03:33Z");
        // 实测序列：ZABEEL03 绕圈中途改用 AAAAAAA，仍是同一架飞机
        assertThat(a.resolveKey("000001", "ZABEEL03", 24.632, 55.565, t)).isEqualTo("000001zabeel03");
        assertThat(a.resolveKey("000001", "AAAAAAA", 24.734, 55.624, t.plusSeconds(64))).isEqualTo("000001zabeel03");
        // 釜山附近同一地址的另一架飞机：飞不到，不并入
        assertThat(a.resolveKey("000001", null, 35.088, 128.688, t.plusSeconds(120))).isEqualTo("000001");
        // 之后的无呼号点按位置归属：迪拜的归 ZABEEL03，釜山的归地址本身
        assertThat(a.resolveKey("000001", "", 24.809, 55.517, t.plusSeconds(127))).isEqualTo("000001zabeel03");
        assertThat(a.resolveKey("000001", null, 35.064, 128.705, t.plusSeconds(184))).isEqualTo("000001");
        // 正常地址不变
        assertThat(a.resolveKey("896386", "ABY313", 25, 55, t)).isEqualTo("896386");
    }
}
