package com.basira.iam;

import static org.assertj.core.api.Assertions.assertThat;

import com.basira.iam.domain.DelegationStatus;
import com.basira.iam.domain.PasswordPolicy;
import com.basira.iam.domain.IamErrors;
import com.basira.iam.domain.Totp;
import com.basira.sdk.core.error.ErrorCode;
import com.basira.sdk.core.error.ErrorMessages;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class DomainTest {

    @Test
    void totpMatchesRfc6238VectorAndRejectsReplay() {
        byte[] secret = "12345678901234567890".getBytes(StandardCharsets.US_ASCII);
        // RFC 6238 附录 B：T=59s → 94287082，取后 6 位
        assertThat(Totp.code(secret, Totp.stepOf(Instant.ofEpochSecond(59)))).isEqualTo("287082");
        Instant now = Instant.ofEpochSecond(1_111_111_109L);
        String code = Totp.code(secret, Totp.stepOf(now));
        long step = Totp.verify(secret, code, now, -1).orElseThrow();
        assertThat(Totp.verify(secret, code, now, step)).isEmpty();
        assertThat(Totp.verify(secret, "12345", now, -1)).isEmpty();
        assertThat(Totp.base32(new byte[] {(byte) 0xFF})).isEqualTo("74");
    }

    @Test
    void passwordPolicyDefaults() {
        PasswordPolicy p = PasswordPolicy.DEFAULT;
        assertThat(p.violations("Abcdefgh12!", "U001")).isEmpty();
        assertThat(p.violations("short1A!", "U001")).contains(Msg.of("iam.password.min_length", 10));
        assertThat(p.violations("abcdefghijkl", "U001")).contains(Msg.of("iam.password.min_classes", 3));
        assertThat(p.violations("Pass-u001-Word", "U001")).contains(Msg.of("iam.password.contains_employee_no"));
    }

    @Test
    void errorMessagesAreTranslatedAndEveryKeyInCodeExists() throws IOException {
        ErrorMessages messages = ErrorMessages.shared();
        List<ErrorCode> codes = new ArrayList<>(ErrorMessages.codesOf(IamErrors.class));
        codes.addAll(ErrorMessages.codesOf(SdkErrors.class));
        assertThat(messages.missingTranslations(codes)).isEmpty();
        // 代码中引用的每个消息键都必须有文本（拼错的键在这里发现）
        Pattern key = Pattern.compile("Msg\\.of\\(\"([a-z0-9_.]+)\"");
        List<String> missing = new ArrayList<>();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path f : files.filter(x -> x.toString().endsWith(".java")).toList()) {
                Matcher m = key.matcher(Files.readString(f));
                while (m.find()) {
                    if (!messages.has(m.group(1))) {
                        missing.add(f.getFileName() + ":" + m.group(1));
                    }
                }
            }
        }
        assertThat(missing).isEmpty();
        assertThat(messages.render(Msg.of("iam.password.reused", 5), "en")).isEqualTo("Must not match any of the last 5 passwords.");
    }

    @Test
    void delegationStateMachine() {
        assertThat(DelegationStatus.PENDING_SECURITY.canMoveTo(DelegationStatus.ACTIVE)).isFalse();
        assertThat(DelegationStatus.PENDING_ORG.canMoveTo(DelegationStatus.ACTIVE)).isTrue();
        assertThat(DelegationStatus.ACTIVE.canMoveTo(DelegationStatus.CANCELLED)).isFalse();
        assertThat(DelegationStatus.EXPIRED.canMoveTo(DelegationStatus.ACTIVE)).isFalse();
    }
}
