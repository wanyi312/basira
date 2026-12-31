package com.basira.sdk.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.ErrorMessages;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ErrorMessagesTest {

    private final ErrorMessages messages = ErrorMessages.shared();

    @Test
    void sdkTranslationsAreComplete() {
        assertThat(messages.missingTranslations(ErrorMessages.codesOf(SdkErrors.class))).isEmpty();
    }

    @Test
    void resolvesLanguageFromAcceptLanguage() {
        assertThat(ErrorMessages.resolveLanguage(null)).isEqualTo("zh");
        assertThat(ErrorMessages.resolveLanguage("ar-SA,ar;q=0.9,en;q=0.8")).isEqualTo("ar");
        assertThat(ErrorMessages.resolveLanguage("en-US")).isEqualTo("en");
        assertThat(ErrorMessages.resolveLanguage("fr-FR,en;q=0.5")).isEqualTo("en");
        assertThat(ErrorMessages.resolveLanguage("fr-FR")).isEqualTo("zh");
        assertThat(ErrorMessages.resolveLanguage("zh-CN")).isEqualTo("zh");
        assertThat(ErrorMessages.resolveLanguage("ar;q=0,en")).isEqualTo("en");
        assertThat(ErrorMessages.resolveLanguage("@@not a header")).isEqualTo("zh");
    }

    @Test
    void codeMessagesAndReasonsAreLocalized() {
        BasiraException plain = new BasiraException(SdkErrors.NOT_FOUND);
        assertThat(plain.localizedMessage("zh")).isEqualTo("对象不存在");
        assertThat(plain.localizedMessage("en")).isEqualTo("The requested object does not exist.");
        assertThat(plain.localizedMessage("ar")).isEqualTo("العنصر المطلوب غير موجود.");
        assertThat(plain.getMessage()).isEqualTo("对象不存在");

        BasiraException withArgs = new BasiraException(SdkErrors.ILLEGAL_STATE_TRANSITION,
                Msg.of("sdk.task.illegal_transition", "RUNNING", "QUEUED"), Map.of("task", "T-1"));
        assertThat(withArgs.localizedMessage("en")).isEqualTo("Task status cannot change from RUNNING to QUEUED.");
        assertThat(withArgs.getMessage()).isEqualTo("任务状态不能从 RUNNING 变为 QUEUED");
        assertThat(withArgs.details()).containsEntry("task", "T-1");
    }

    @Test
    void multipleReasonsUseTheLanguageSeparatorAndUnknownKeysFallBack() {
        List<Msg> reasons = List.of(Msg.of("sdk.task.max_attempts"), Msg.of("sdk.org.change_owner"));
        BasiraException e = new BasiraException(SdkErrors.VALIDATION, reasons, Map.of(), null);
        assertThat(e.localizedMessage("zh")).isEqualTo("已达到最大重试次数；不能修改数据的所属组织");
        assertThat(e.localizedMessage("en"))
                .isEqualTo("The maximum number of retries has been reached. The owning organization of the data cannot be changed.");
        // 未知语言按中文；没有文本的键原样返回，便于测试发现
        assertThat(e.localizedMessage("fr")).isEqualTo(e.localizedMessage("zh"));
        assertThat(new BasiraException(SdkErrors.VALIDATION, Msg.of("no.such.key")).localizedMessage("en"))
                .isEqualTo("no.such.key");
    }

    @Test
    void argumentsAreInsertedVerbatim() {
        // 数字始终使用西方数字；超出范围的占位符和非数字的花括号保持原样
        assertThat(messages.render(Msg.of("sdk.task.illegal_transition", 1, 2), "ar"))
                .isEqualTo("لا يمكن تغيير حالة المهمة من 1 إلى 2.");
        assertThat(messages.render(Msg.of("x {0} {1} {a} {"), "en")).isEqualTo("x {0} {1} {a} {");
    }
}
