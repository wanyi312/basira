package com.basira.sdk.security;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.crypto.TokenVerifier;
import com.basira.sdk.core.error.BasiraException;
import com.basira.sdk.core.error.ErrorMessages;
import com.basira.sdk.core.id.Ids;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 每个请求都在本服务内重新校验令牌，不信任网关转发的明文请求头（系统不做网络隔离，请求头可以伪造）。
 * 公开路径（登录、JWKS 等）不要求令牌，但仍然设置链路 ID。
 */
public class BasiraAuthenticationFilter extends OncePerRequestFilter {

    public static final String TRACE_HEADER = "X-Trace-Id";
    public static final String SERVICE_ORG_HEADER = "X-Basira-Org-Id";

    private final TokenVerifier verifier;
    private final ContextFactory contextFactory;
    private final List<String> publicPaths;
    private final ObjectMapper json;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public BasiraAuthenticationFilter(TokenVerifier verifier, ContextFactory contextFactory, List<String> publicPaths,
                                      ObjectMapper json) {
        this.verifier = verifier;
        this.contextFactory = contextFactory;
        this.publicPaths = List.copyOf(publicPaths);
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        String traceId = traceIdOf(req);
        resp.setHeader(TRACE_HEADER, traceId);
        String path = req.getRequestURI().substring(req.getContextPath().length());
        if (publicPaths.stream().anyMatch(p -> matcher.match(p, path))) {
            chain.doFilter(req, resp);
            return;
        }
        BasiraContext ctx;
        try {
            String auth = req.getHeader("Authorization");
            if (auth == null || !auth.startsWith("Bearer ")) {
                throw new BasiraException(com.basira.sdk.core.error.SdkErrors.TOKEN_INVALID);
            }
            Map<String, Object> claims = verifier.verify(auth.substring(7).trim());
            ctx = contextFactory.build(claims, traceId, req.getRemoteAddr(), req.getHeader(SERVICE_ORG_HEADER));
        } catch (BasiraException e) {
            writeError(req, resp, e, traceId);
            return;
        }
        ContextHolder.set(ctx);
        try {
            chain.doFilter(req, resp);
        } finally {
            ContextHolder.clear();
        }
    }

    private static final java.util.regex.Pattern TRACEPARENT =
            java.util.regex.Pattern.compile("[0-9a-f]{2}-([0-9a-f]{32})-[0-9a-f]{16}-[0-9a-f]{2}");

    /** 链路 ID：优先取 W3C {@code traceparent} 中的 trace-id，其次 {@code X-Trace-Id}，都没有时生成。 */
    static String traceIdOf(HttpServletRequest req) {
        String tp = req.getHeader("traceparent");
        if (tp != null) {
            java.util.regex.Matcher m = TRACEPARENT.matcher(tp.trim().toLowerCase(java.util.Locale.ROOT));
            if (m.matches() && !m.group(1).equals("0".repeat(32))) {
                return m.group(1);
            }
        }
        String t = req.getHeader(TRACE_HEADER);
        return t != null && t.matches("[A-Za-z0-9-]{8,64}") ? t : Ids.ulid();
    }

    private void writeError(HttpServletRequest req, HttpServletResponse resp, BasiraException e, String traceId)
            throws IOException {
        resp.setStatus(e.errorCode().httpStatus());
        resp.setContentType(MediaType.APPLICATION_JSON_VALUE);
        resp.setCharacterEncoding("UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", e.errorCode().code());
        body.put("message", e.localizedMessage(ErrorMessages.resolveLanguage(req.getHeader("Accept-Language"))));
        body.put("data", null);
        body.put("trace_id", traceId);
        json.writeValue(resp.getOutputStream(), body);
    }
}
