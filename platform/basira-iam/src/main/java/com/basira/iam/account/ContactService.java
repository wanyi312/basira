package com.basira.iam.account;

import com.basira.iam.domain.IamErrors;
import com.basira.sdk.core.crypto.FieldCipher;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.core.error.SdkErrors;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 账号联系方式（手机号、邮箱）：AES-GCM 加密存于 {@code phone_enc}、{@code email_enc}。
 * 列表只返回打码后的值；明文只在本人查看、管理员单独查看（记审计）时返回。
 */
@Service
public class ContactService {

    /** 联系方式；空字符串或 null 表示没有。 */
    public record Contact(String phone, String email) {
    }

    private final JdbcTemplate jdbc;
    private final FieldCipher cipher;

    public ContactService(JdbcTemplate jdbc, FieldCipher cipher) {
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    /** 校验并规范化：手机号去掉空格和横线，允许开头的 +，5–20 位数字；邮箱转小写。 */
    public static Contact normalize(Contact c) {
        if (c == null) {
            return new Contact(null, null);
        }
        String phone = c.phone() == null ? null : c.phone().replaceAll("[\\s-]", "");
        if (phone != null && phone.isEmpty()) {
            phone = null;
        }
        if (phone != null && !phone.matches("\\+?\\d{5,20}")) {
            throw new BasiraException(SdkErrors.VALIDATION, Msg.of("iam.contact.bad_phone"));
        }
        String email = c.email() == null ? null : c.email().trim().toLowerCase();
        if (email != null && email.isEmpty()) {
            email = null;
        }
        if (email != null && (email.length() > 254 || !email.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+"))) {
            throw new BasiraException(SdkErrors.VALIDATION, Msg.of("iam.contact.bad_email"));
        }
        return new Contact(phone, email);
    }

    /** 整体替换联系方式。{@code orgId} 不为空时限定账号必须属于该组织（组织管理员）。 */
    public void set(String accountId, String orgId, Contact contact) {
        Contact c = normalize(contact);
        int n = jdbc.update("""
                UPDATE iam_account SET phone_enc = ?, email_enc = ?, updated_at = now()
                WHERE id = ? AND (?::text IS NULL OR org_id = ?)""",
                enc(c.phone()), enc(c.email()), accountId, orgId, orgId);
        if (n == 0) {
            throw new BasiraException(orgId == null ? IamErrors.NOT_FOUND : IamErrors.OUT_OF_ORG);
        }
    }

    public Contact get(String accountId, String orgId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT phone_enc, email_enc FROM iam_account WHERE id = ? AND (?::text IS NULL OR org_id = ?)""",
                accountId, orgId, orgId);
        if (rows.isEmpty()) {
            throw new BasiraException(orgId == null ? IamErrors.NOT_FOUND : IamErrors.OUT_OF_ORG);
        }
        return new Contact(dec(rows.get(0).get("phone_enc")), dec(rows.get(0).get("email_enc")));
    }

    /** 把查询结果中的 {@code phone_enc}、{@code email_enc} 换成打码后的 {@code phone}、{@code email}。 */
    public Map<String, Object> masked(Map<String, Object> row) {
        Map<String, Object> m = new LinkedHashMap<>(row);
        Object p = m.remove("phone_enc");
        Object e = m.remove("email_enc");
        m.put("phone", maskPhone(dec(p)));
        m.put("email", maskEmail(dec(e)));
        return m;
    }

    static String maskPhone(String phone) {
        if (phone == null) {
            return null;
        }
        if (phone.length() < 8) {
            return "***";
        }
        return phone.substring(0, 3) + "*".repeat(phone.length() - 7) + phone.substring(phone.length() - 4);
    }

    static String maskEmail(String email) {
        if (email == null) {
            return null;
        }
        int at = email.indexOf('@');
        return email.charAt(0) + "***" + email.substring(at);
    }

    private byte[] enc(String s) {
        return s == null ? null : cipher.encrypt(s.getBytes(StandardCharsets.UTF_8));
    }

    private String dec(Object o) {
        return o == null ? null : new String(cipher.decrypt((byte[]) o), StandardCharsets.UTF_8);
    }
}
