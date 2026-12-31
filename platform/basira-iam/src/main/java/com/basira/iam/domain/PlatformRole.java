package com.basira.iam.domain;

import java.util.Arrays;
import java.util.Optional;

/** 三员角色。每个平台账号只能持有其中一种，且不能持有任何业务角色。 */
public enum PlatformRole {
    SYS_ADMIN, SEC_ADMIN, SEC_AUDITOR;

    public String roleId() {
        return "ROLE-" + name();
    }

    public static Optional<PlatformRole> fromCode(String code) {
        return Arrays.stream(values()).filter(r -> r.name().equals(code)).findFirst();
    }
}
