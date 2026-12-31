package com.basira.iam.web;

import com.basira.iam.account.ContactService;
import com.basira.iam.auth.AuthService;
import com.basira.iam.auth.MfaService;
import com.basira.iam.auth.SessionService;
import com.basira.iam.domain.IamErrors;
import com.basira.sdk.audit.Audited;
import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.Msg;
import com.basira.sdk.web.ApiResponse;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 当前用户的双因素和联系方式（2026-12-17）。代管会话不能使用（以目标组织身份访问时不能改自己的凭证）。
 * 改绑、解绑双因素和重新生成恢复码前要再次输入密码，已绑定时还要输入动态口令或恢复码。
 */
@RestController
public class MeAccountController {

    public record Confirm(String password, String code) {
    }

    public record Code(String code) {
    }

    private final MfaService mfa;
    private final AuthService auth;
    private final SessionService sessions;
    private final ContactService contacts;
    private final JdbcTemplate jdbc;

    public MeAccountController(MfaService mfa, AuthService auth, SessionService sessions, ContactService contacts,
                               JdbcTemplate jdbc) {
        this.mfa = mfa;
        this.auth = auth;
        this.sessions = sessions;
        this.contacts = contacts;
        this.jdbc = jdbc;
    }

    @GetMapping("/me/mfa")
    public ApiResponse<Map<String, Object>> mfaStatus() {
        return ApiResponse.ok(mfa.status(self().actorId()));
    }

    /** 开始绑定或改绑：返回新种子（确认前原有的双因素继续有效）。 */
    @PostMapping("/me/mfa")
    @Audited(action = "iam.mfa:enroll-self", objectType = "account", objectId = "selfId()")
    public ApiResponse<MfaService.Enrollment> begin(@RequestBody Confirm r, HttpServletRequest req) {
        BasiraContext ctx = self();
        auth.confirmIdentity(ctx.actorId(), r.password(), r.code(), req.getRemoteAddr());
        String employeeNo = jdbc.queryForObject("SELECT employee_no FROM iam_account WHERE id = ?", String.class,
                ctx.actorId());
        return ApiResponse.ok(mfa.begin(ctx.actorId(), employeeNo));
    }

    /** 用新种子的第一个动态口令确认；成功后原双因素作废，其他会话下线，返回新的恢复码（只显示一次）。 */
    @PostMapping("/me/mfa/confirm")
    @Transactional
    @Audited(action = "iam.mfa:bind-self", objectType = "account", objectId = "selfId()")
    public ApiResponse<Map<String, Object>> confirm(@RequestBody Code r) {
        BasiraContext ctx = self();
        List<String> codes = mfa.confirm(ctx.actorId(), r.code());
        if (codes.isEmpty()) {
            throw new BasiraException(IamErrors.BAD_CONFIRMATION);
        }
        int revoked = sessions.revokeOthers(ctx.actorId(), ctx.sessionId(), "MFA_CHANGED");
        return ApiResponse.ok(Map.of("recovery_codes", codes, "sessions_revoked", revoked));
    }

    @PostMapping("/me/mfa/recovery-codes")
    @Transactional
    @Audited(action = "iam.mfa:recovery-codes-self", objectType = "account", objectId = "selfId()")
    public ApiResponse<Map<String, Object>> recoveryCodes(@RequestBody Confirm r, HttpServletRequest req) {
        BasiraContext ctx = self();
        if (!mfa.hasActive(ctx.actorId())) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.mfa.not_bound"));
        }
        auth.confirmIdentity(ctx.actorId(), r.password(), r.code(), req.getRemoteAddr());
        return ApiResponse.ok(Map.of("recovery_codes", mfa.regenerateRecoveryCodes(ctx.actorId())));
    }

    /** 解绑。账号要求双因素（平台、公共组织账号或管理员设置为必须）时不能解绑。 */
    @DeleteMapping("/me/mfa")
    @Transactional
    @Audited(action = "iam.mfa:unbind-self", objectType = "account", objectId = "selfId()")
    public ApiResponse<Void> unbind(@RequestBody Confirm r, HttpServletRequest req) {
        BasiraContext ctx = self();
        if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT mfa_required FROM iam_account WHERE id = ?",
                Boolean.class, ctx.actorId()))) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.mfa.required"));
        }
        if (!mfa.hasActive(ctx.actorId())) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.mfa.not_bound"));
        }
        auth.confirmIdentity(ctx.actorId(), r.password(), r.code(), req.getRemoteAddr());
        mfa.reset(ctx.actorId());
        sessions.revokeOthers(ctx.actorId(), ctx.sessionId(), "MFA_CHANGED");
        return ApiResponse.ok(null);
    }

    @GetMapping("/me/contact")
    public ApiResponse<ContactService.Contact> contact() {
        return ApiResponse.ok(contacts.get(self().actorId(), null));
    }

    @PutMapping("/me/contact")
    @Audited(action = "iam.contact:update-self", objectType = "account", objectId = "selfId()")
    public ApiResponse<ContactService.Contact> updateContact(@RequestBody ContactService.Contact r) {
        String id = self().actorId();
        contacts.set(id, null, r);
        return ApiResponse.ok(contacts.get(id, null));
    }

    /** 审计表达式用：当前账号 ID。 */
    public String selfId() {
        return ContextHolder.require().actorId();
    }

    private static BasiraContext self() {
        BasiraContext ctx = ContextHolder.require();
        if (ctx.isDelegated() || ctx.isService()) {
            throw new BasiraException(IamErrors.BAD_STATE, Msg.of("iam.me.delegated"));
        }
        return ctx;
    }
}
