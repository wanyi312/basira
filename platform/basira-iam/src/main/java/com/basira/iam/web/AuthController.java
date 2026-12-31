package com.basira.iam.web;

import com.basira.iam.auth.AuthService;
import com.basira.iam.auth.MfaService;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.web.ApiResponse;
import com.nimbusds.jose.jwk.JWKSet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.constraints.NotBlank;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 登录相关接口。除 logout 和 password/change 外均为公开路径（见 application.yml）。 */
@RestController
public class AuthController {

    public record LoginRequest(@NotBlank String employeeNo, @NotBlank String password) {
    }

    public record TicketCode(@NotBlank String ticket, @NotBlank String code) {
    }

    public record Ticket(@NotBlank String ticket) {
    }

    public record TicketPassword(@NotBlank String ticket, @NotBlank String newPassword) {
    }

    public record ChangePassword(@NotBlank String oldPassword, @NotBlank String newPassword) {
    }

    public record Refresh(@NotBlank String refreshToken) {
    }

    private final AuthService auth;
    private final JWKSet publicKeys;

    public AuthController(AuthService auth, JWKSet iamPublicKeys) {
        this.auth = auth;
        this.publicKeys = iamPublicKeys;
    }

    @PostMapping("/auth/login")
    public ApiResponse<AuthService.LoginResult> login(@jakarta.validation.Valid @RequestBody LoginRequest r,
                                                      HttpServletRequest req) {
        return ApiResponse.ok(auth.login(r.employeeNo(), r.password(), req.getRemoteAddr(), req.getHeader("User-Agent")));
    }

    @PostMapping("/auth/mfa/verify")
    public ApiResponse<AuthService.LoginResult> verify(@RequestBody TicketCode r, HttpServletRequest req) {
        return ApiResponse.ok(auth.verifyMfa(r.ticket(), r.code(), req.getRemoteAddr(), req.getHeader("User-Agent")));
    }

    @PostMapping("/auth/mfa/enroll")
    public ApiResponse<MfaService.Enrollment> enroll(@RequestBody Ticket r) {
        return ApiResponse.ok(auth.beginEnroll(r.ticket()));
    }

    @PostMapping("/auth/mfa/enroll/confirm")
    public ApiResponse<AuthService.LoginResult> confirm(@RequestBody TicketCode r, HttpServletRequest req) {
        return ApiResponse.ok(auth.confirmEnroll(r.ticket(), r.code(), req.getRemoteAddr(), req.getHeader("User-Agent")));
    }

    @PostMapping("/auth/password/change-by-ticket")
    public ApiResponse<AuthService.LoginResult> changeByTicket(@RequestBody TicketPassword r, HttpServletRequest req) {
        return ApiResponse.ok(auth.changePasswordByTicket(r.ticket(), r.newPassword(), req.getRemoteAddr(),
                req.getHeader("User-Agent")));
    }

    /** 已登录用户修改密码（需要令牌）。 */
    @PostMapping("/auth/password/change")
    public ApiResponse<Void> change(@RequestBody ChangePassword r) {
        var ctx = ContextHolder.require();
        auth.changePassword(ctx.actorId(), ctx.sessionId(), r.oldPassword(), r.newPassword());
        return ApiResponse.ok(null);
    }

    @PostMapping("/auth/refresh")
    public ApiResponse<AuthService.Tokens> refresh(@RequestBody Refresh r) {
        return ApiResponse.ok(auth.refresh(r.refreshToken()));
    }

    @PostMapping("/auth/logout")
    public ApiResponse<Void> logout() {
        auth.logout(ContextHolder.require().sessionId());
        return ApiResponse.ok(null);
    }

    @GetMapping("/.well-known/jwks.json")
    public Map<String, Object> jwks() {
        return publicKeys.toJSONObject();
    }
}
