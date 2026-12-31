package com.basira.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.model.copilot.Brief;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BriefTest {

    @Test
    void likelihoodTakesTheLongestTermAndNegatedStatusWordsAreNotClaims() {
        Brief.Parsed p = Brief.parse("[[BLUF]]\nx [S1]\n[[KEY_JUDGMENTS]]\n1. 很不可能：对方撤离 [S1]\n2. unlikely to move [S1]\n"
                + "3. 可能 再次靠港 [S2]\n[[GAPS]]\n- 船东不明\n", "zh", Set.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> kj = (List<Map<String, Object>>) p.sections().get("key_judgments");
        assertThat(kj).extracting(j -> j.get("likelihood")).containsExactly("很不可能", "unlikely", "可能");
        assertThat(p.warnings()).isEmpty();
        // 标记的常见变体（英式拼写、大小写）也能识别
        Brief.Parsed v = Brief.parse("[[BLUF]]\nx [S1]\n[[Key Judgements]]\n- 很可能：返航 [S1]\n[[gaps]]\n- 位置 => 查 AIS\n", "zh", Set.of());
        assertThat(v.warnings()).doesNotContain(Brief.SECTION_PARSE_FAILED);
        assertThat((List<?>) v.sections().get("key_judgments")).hasSize(1);
        assertThat((List<?>) v.sections().get("gaps")).hasSize(1);
        // 近义说法记为标准用语；自造的“大致可能”不能当成“可能”；开头的强调符号可以去掉
        Brief.Parsed q = Brief.parse("[[BLUF]]\nx [S1]\n[[KEY_JUDGMENTS]]\n- 非常可能 对方撤离 [S1]\n- 大致可能 对方撤离 [S1]\n"
                + "- **很可能**：再次靠港 [S1]\n- 大致均等机会：返航 [S1]\n", "zh", Set.of());
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> qj = (List<Map<String, Object>>) q.sections().get("key_judgments");
        assertThat(qj).extracting(j -> j.get("likelihood")).containsExactly("很可能", null, "很可能", "大致相当");
        assertThat(q.warnings()).containsExactly(Brief.UNKNOWN_LIKELIHOOD_TERM);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> gaps = (List<Map<String, Object>>) p.sections().get("gaps");
        assertThat(gaps.get(0)).containsEntry("text", "船东不明").containsEntry("suggestion", null);

        assertThat(Brief.parse("[[BLUF]]\nThe report is unconfirmed [S1]. It is not verified [S1].\n[[KEY_JUDGMENTS]]\n- likely x [S1]",
                "en", Set.of()).warnings()).isEmpty();
        assertThat(Brief.parse("[[BLUF]]\n该关系已核实 [S1]。\n[[KEY_JUDGMENTS]]\n- 很可能 x [S1]", "zh", Set.of("S2")).warnings())
                .containsExactly(Brief.STATUS_CLAIM);
        assertThat(Brief.parse("[[BLUF]]\n该关系已核实 [S2]。\n[[KEY_JUDGMENTS]]\n- 很可能 x [S1]", "zh", Set.of("S2")).warnings()).isEmpty();
        assertThat(Brief.parse("[[BLUF]]\nمرجح جدًا أن السفينة [S1]\n[[KEY_JUDGMENTS]]\n- غير مرجح جدًا أن تعود [S1]", "ar", Set.of())
                .sections().get("key_judgments").toString()).contains("غير مرجح جدًا");
    }

    @Test
    void textWithoutMarkersGoesToBlufWithAWarning() {
        Brief.Parsed p = Brief.parse("Just a paragraph [S1].", "en", Set.of());
        assertThat(p.sections().get("bluf")).isEqualTo("Just a paragraph [S1].");
        assertThat(p.warnings()).containsExactly(Brief.SECTION_PARSE_FAILED);
        // 标记前的文字并入 BLUF
        Brief.Parsed q = Brief.parse("Intro.\n[[BLUF]]\nBottom line [S1].\n[[KEY_JUDGMENTS]]\n- likely a [S1]", "en", Set.of());
        assertThat(q.sections().get("bluf")).isEqualTo("Intro.\nBottom line [S1].");
    }
}
