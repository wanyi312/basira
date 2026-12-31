package com.basira.source.situation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

class MilitaryClassifierTest {

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void recognisesMilitaryByAddressCallsignOrType() {
        assertThat(MilitaryClassifier.reason("ae1234", "", "Unknown")).isEqualTo("hex");      // 美国军用地址段
        assertThat(MilitaryClassifier.reason("adf7c7", "", "")).isNull();                     // 美国民用段最后一个地址
        assertThat(MilitaryClassifier.reason("4ca123", "RCH871", "")).isEqualTo("callsign");
        assertThat(MilitaryClassifier.reason("896c6c", "UAF1350", "CL60")).isEqualTo("callsign");
        assertThat(MilitaryClassifier.reason("800792", "VUAUE", "C17")).isEqualTo("type");
        // 民航不受影响：前缀相同但后面不是数字、普通机型
        assertThat(MilitaryClassifier.reason("4ca123", "SAMSUNG", "B738")).isNull();
        assertThat(MilitaryClassifier.reason("896123", "UAE194", "A388")).isNull();
        assertThat(MilitaryClassifier.reason("zzzzzz", null, null)).isNull();
        assertThat(MilitaryClassifier.category("K35R")).isEqualTo("tanker");
        assertThat(MilitaryClassifier.category("C17")).isEqualTo("cargo");
        assertThat(MilitaryClassifier.category("CL60")).isEqualTo("default");
    }

    @Test
    void movesMatchesIntoMilitaryListOnce() throws Exception {
        ObjectNode root = (ObjectNode) json.readTree("""
                {"commercial_flights":[
                   {"icao24":"800792","callsign":"VUAUE","model":"C17","lat":29.7,"lng":76.7},
                   {"icao24":"896123","callsign":"UAE194","model":"A388","lat":25,"lng":55}],
                 "private_jets":[{"icao24":"AE07E1","callsign":"","model":"GLF5","lat":24,"lng":54}],
                 "military_flights":[{"icao24":"ae07e1","callsign":"OLD","lat":1,"lng":1}],
                 "tracked_flights":[{"icao24":"800796","callsign":"VUAUI","model":"C17"}]}
                """);
        assertThat(MilitaryClassifier.apply(root)).isEqualTo(2);
        assertThat(root.get("commercial_flights")).hasSize(1);
        assertThat(root.get("private_jets")).isEmpty();
        assertThat(root.get("tracked_flights")).hasSize(1);   // 重点跟踪飞机不动
        // 旧的同一架被新位置替换，不重复
        assertThat(root.get("military_flights")).hasSize(2);
        assertThat(root.at("/military_flights/0/lat").asDouble()).isEqualTo(24);
        assertThat(root.at("/military_flights/0/military_reason").asText()).isEqualTo("hex");
        assertThat(root.at("/military_flights/1/military_type").asText()).isEqualTo("cargo");
        assertThat(root.at("/military_flights/1/type").asText()).isEqualTo("military_flight");
    }

    @Test
    void createsMilitaryListWhenMissing() throws Exception {
        ObjectNode root = (ObjectNode) json.readTree("{\"private_flights\":[{\"icao24\":\"43c001\",\"callsign\":\"RRR6631\",\"model\":\"A332\"}]}");
        assertThat(MilitaryClassifier.apply(root)).isEqualTo(1);
        assertThat(root.get("military_flights")).hasSize(1);
        assertThat(root.get("private_flights")).isEmpty();
    }
}
