package com.basira.iam.domain;

import com.basira.sdk.core.error.Msg;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 密码策略（等保三级：复杂度、定期更换、不能复用）。默认值见《账号权限服务与公共SDK详细设计》1.7。
 *
 * @param minClasses 大写、小写、数字、符号四类中至少包含几类
 */
public record PasswordPolicy(int minLength, int minClasses, int maxAgeDays, int history) {

    public static final PasswordPolicy DEFAULT = new PasswordPolicy(10, 3, 90, 5);

    /** @return 不满足的规则（可翻译的说明）；为空表示通过 */
    public List<Msg> violations(String password, String employeeNo) {
        List<Msg> v = new ArrayList<>();
        if (password == null || password.length() < minLength) {
            v.add(Msg.of("iam.password.min_length", minLength));
            if (password == null) {
                return v;
            }
        }
        if (password.length() > 64) {
            v.add(Msg.of("iam.password.max_length", 64));
        }
        int classes = 0;
        classes += password.chars().anyMatch(Character::isUpperCase) ? 1 : 0;
        classes += password.chars().anyMatch(Character::isLowerCase) ? 1 : 0;
        classes += password.chars().anyMatch(Character::isDigit) ? 1 : 0;
        classes += password.chars().anyMatch(c -> !Character.isLetterOrDigit(c)) ? 1 : 0;
        if (classes < minClasses) {
            v.add(Msg.of("iam.password.min_classes", minClasses));
        }
        if (employeeNo != null && !employeeNo.isBlank()
                && password.toLowerCase(Locale.ROOT).contains(employeeNo.toLowerCase(Locale.ROOT))) {
            v.add(Msg.of("iam.password.contains_employee_no"));
        }
        if (password.chars().anyMatch(Character::isWhitespace)) {
            v.add(Msg.of("iam.password.whitespace"));
        }
        return v;
    }
}
