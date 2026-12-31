package com.basira.source.adapter.ais;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.source.adapter.Normalized;
import com.basira.source.adapter.RawRecord;
import com.basira.source.adapter.SourceContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class AisTest {

    static final ObjectMapper JSON = new ObjectMapper();

    static final SourceContext CTX = new SourceContext() {
        public String sourceId() { return "AIS-T"; }
        public String sourceName() { return "t"; }
        public com.fasterxml.jackson.databind.JsonNode config() { return JSON.createObjectNode(); }
        public List<Area> areas() { return List.of(); }
        public com.basira.source.adapter.EgressHttp http() { throw new UnsupportedOperationException(); }
        public java.util.Optional<String> credential() { return java.util.Optional.empty(); }
        public java.time.Clock clock() { return java.time.Clock.systemUTC(); }
    };

    @Test
    void areasCrossingTheAntimeridianAreSplit() {
        List<Ais.Box> boxes = Ais.boxes(List.of(new SourceContext.Area("A", "白令海峡", 65.0, 179.5, 100)));
        assertThat(boxes).hasSize(2);
        assertThat(boxes.get(0).east()).isEqualTo(180);
        assertThat(boxes.get(1).west()).isEqualTo(-180);
        assertThat(boxes.get(1).east()).isLessThan(-170);
        Ais.Box b = Ais.boxes(List.of(new SourceContext.Area("B", "迪拜", 25.0, 55.0, 111))).get(0);
        assertThat(b.south()).isCloseTo(24.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(b.north()).isCloseTo(26.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(b.east() - b.west()).isGreaterThan(2.0); // 经度方向按纬度放大
    }

    @Test
    void unavailableValuesAreDropped() {
        assertThat(Ais.speed(102.3)).isNull();
        assertThat(Ais.speed(14.0)).isEqualTo(14.0);
        assertThat(Ais.heading(511.0, 360.0)).isNull();
        assertThat(Ais.heading(511.0, 87.0)).isEqualTo(87.0);
        assertThat(Ais.heading(90.0, 87.0)).isEqualTo(90.0);
        assertThat(Ais.validPosition(91, 181)).isFalse();
        assertThat(Ais.validMmsi("000000000")).isFalse();
        assertThat(Ais.validMmsi("21123456")).isFalse();
        assertThat(Ais.clean("SEA STAR@@@@  ")).isEqualTo("SEA STAR");
        assertThat(Ais.clean("@@@@")).isNull();
    }

    @Test
    void aisstreamMessagesAreNormalized() throws Exception {
        AisStreamAdapter a = new AisStreamAdapter();
        Instant fallback = Instant.parse("2026-12-16T00:00:00Z");
        assertThat(AisStreamAdapter.time("2022-12-29 18:22:32.318353 +0000 UTC", fallback))
                .isEqualTo(Instant.parse("2022-12-29T18:22:32.318353Z"));
        assertThat(AisStreamAdapter.time("garbage", fallback)).isEqualTo(fallback);
        String classB = "{\"MessageType\":\"StandardClassBPositionReport\",\"MetaData\":{\"MMSI\":366999711,\"ShipName\":\"\","
                + "\"time_utc\":\"2022-12-29 18:22:32 +0000 UTC\"},\"Message\":{\"StandardClassBPositionReport\":{\"Cog\":360,"
                + "\"Latitude\":37.8,\"Longitude\":-122.4,\"Sog\":102.3,\"TrueHeading\":511,\"UserID\":366999711,\"Valid\":true}}}";
        List<Normalized> out = a.normalize(CTX, new RawRecord("-", JSON.readTree(classB), fallback));
        Normalized.TrackPoint p = (Normalized.TrackPoint) out.get(0);
        assertThat(p.trackKey()).isEqualTo("366999711");
        assertThat(p.speedKt()).isNull();
        assertThat(p.headingDeg()).isNull();
        assertThat(p.callsign()).isNull();
        assertThatThrownBy(() -> a.normalize(CTX, new RawRecord("-", JSON.readTree("{\"error\":\"Api Key Is Not Valid\"}"), fallback)))
                .hasMessageContaining("Api Key");
        assertThat(a.validateConfig(JSON.readTree("{\"bounding_boxes\":[[[95,0],[1,1]]],\"message_types\":[\"Bogus\"]}")))
                .containsExactlyInAnyOrder("bounding_boxes", "message_types");
        assertThat(a.validateConfig(JSON.readTree("{\"bounding_boxes\":[[[24,54],[27,57]]],\"mmsi\":[\"211234567\"]}"))).isEmpty();
    }
}
