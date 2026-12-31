package com.basira.data;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.basira.data.blob.SigV4;
import com.basira.data.ontology.Ontology;
import com.basira.sdk.core.error.BasiraException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DataUnitTest {

    /** AWS 文档中的预签名示例（Signature Version 4，查询参数签名）。 */
    @Test
    void presignMatchesAwsReferenceExample() {
        SigV4 s = new SigV4("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", "us-east-1");
        URI u = s.presign("GET", URI.create("https://examplebucket.s3.amazonaws.com/test.txt"),
                Instant.parse("2013-05-24T00:00:00Z"), Duration.ofSeconds(86400));
        assertThat(u.toString()).endsWith("X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404");
        assertThat(u.getRawQuery()).contains("X-Amz-Credential=AKIAIOSFODNN7EXAMPLE%2F20130524%2Fus-east-1%2Fs3%2Faws4_request");
    }

    @Test
    void ontologyChecksHierarchyPropertiesAndRelations() {
        Ontology o = Ontology.parse(DataFlowTest.ontology(1));
        assertThat(o.entityTypeForWrite("org")).isEqualTo("organization");
        assertThatThrownBy(() -> o.entityTypeForWrite("platform")).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> o.entityTypeForWrite("spaceship")).isInstanceOf(BasiraException.class);
        assertThat(o.withDescendants("platform")).contains("vessel", "warship", "aircraft").doesNotContain("unit");
        // 子类型继承父类型的属性
        o.checkIdentifiers("warship", Map.of("mmsi", "412345678"));
        assertThatThrownBy(() -> o.checkIdentifiers("warship", Map.of("flag", "CN"))).isInstanceOf(BasiraException.class);
        o.checkProperties("vessel", Map.of("flag", "IR", "tonnage", 12));
        assertThatThrownBy(() -> o.checkProperties("vessel", Map.of("tonnage", "big"))).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> o.checkProperties("vessel", Map.of("flag", List.of("CN", "US")))).isInstanceOf(BasiraException.class);
        // 主客体可以是约束类型的子类型；互逆关系换成正向
        assertThat(o.relation("operated_by", "warship", "unit").swap()).isFalse();
        Ontology.RelationRef inv = o.relation("commands", "organization", "unit");
        assertThat(inv.swap()).isTrue();
        assertThat(inv.type().code()).isEqualTo("subordinate_of");
        assertThatThrownBy(() -> o.relation("operated_by", "unit", "vessel")).isInstanceOf(BasiraException.class);
        assertThatThrownBy(() -> o.relation("commands", "unit", "organization")).isInstanceOf(BasiraException.class);
    }

    @Test
    void cyclicOntologyIsRejected() {
        Map<String, Object> bad = Map.of("version", 1, "entity_types", List.of(
                Map.of("code", "a", "parent", "b"), Map.of("code", "b", "parent", "a")));
        assertThatThrownBy(() -> Ontology.parse(bad)).isInstanceOf(IllegalArgumentException.class);
    }
}
