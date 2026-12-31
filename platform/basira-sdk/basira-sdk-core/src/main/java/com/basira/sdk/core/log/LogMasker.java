package com.basira.sdk.core.log;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 日志脱敏：令牌、密码、动态口令、密钥等不能出现在日志中。所有服务的 JSON 日志都经过这里（见部署设计 日志 一节）。
 * 规则只针对“字段名 = 值”“字段名: 值”“Bearer 令牌”和 JWT 本身；业务文本不做改动。
 */
public final class LogMasker {

    private static final String MASK = "***";

    /** 字段名（不区分大小写，允许下划线、横线、驼峰）后跟 = 或 :，值为引号内或到分隔符为止。 */
    private static final Pattern FIELD = Pattern.compile(
            "(?i)(\"?(?:password|passwd|pwd|new_?password|old_?password|secret|client_?secret|secret_?key|access_?key"
                    + "|api_?key|token|access_?token|refresh_?token|id_?token|otp|totp|mfa_?code|recovery_?codes?"
                    + "|authorization|cookie|set-cookie|private_?key)\"?\\s*[=:]\\s*)(\"[^\"]*\"|[^\\s,;&}\\]]+)");
    private static final Pattern BEARER = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+");
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]+");
    /** 预签名地址中的签名参数。 */
    private static final Pattern SIGNED_URL = Pattern.compile("(?i)([?&](?:X-Amz-Signature|X-Amz-Credential|signature)=)[^&\\s\"]+");

    private LogMasker() {
    }

    public static String mask(String s) {
        if (s == null || s.isEmpty()) {
            return s;
        }
        String out = JWT.matcher(s).replaceAll(MASK);
        out = BEARER.matcher(out).replaceAll("$1" + MASK);
        out = SIGNED_URL.matcher(out).replaceAll("$1" + MASK);
        Matcher m = FIELD.matcher(out);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String value = m.group(2);
            String replacement = value.startsWith("\"") ? "\"" + MASK + "\"" : MASK;
            m.appendReplacement(sb, Matcher.quoteReplacement(m.group(1) + replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }
}
