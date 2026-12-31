package com.basira.sdk.security;

import java.util.regex.Pattern;

/** 权限点编码工具：{@code <域>.<资源>:<操作>}，全部小写。 */
public final class Permissions {

    private static final Pattern FORMAT = Pattern.compile("[a-z][a-z0-9]*\\.[a-z][a-z0-9-]*:[a-z][a-z0-9-]*");

    private Permissions() {
    }

    public static boolean isValid(String code) {
        return code != null && FORMAT.matcher(code).matches();
    }

    /** 资源段，例如 {@code biz.report:submit} → {@code report}。 */
    public static String resourceOf(String code) {
        int dot = code.indexOf('.');
        int colon = code.indexOf(':');
        return code.substring(dot + 1, colon);
    }
}
