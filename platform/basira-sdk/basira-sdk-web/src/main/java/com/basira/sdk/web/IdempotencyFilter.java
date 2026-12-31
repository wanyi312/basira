package com.basira.sdk.web;

import com.basira.sdk.context.BasiraContext;
import com.basira.sdk.context.ContextHolder;
import com.basira.sdk.core.error.ErrorCode;
import com.basira.sdk.core.error.ErrorMessages;
import com.basira.sdk.core.error.SdkErrors;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * 写请求（POST/PUT/PATCH/DELETE）必须带 {@code Idempotency-Key}。同一账号、同一个键在 24 小时内重复提交时，
 * 直接返回第一次的结果；第一次仍在处理中时返回 409。服务端错误（5xx）不缓存，允许重试。
 * 必须排在认证过滤器之后（需要上下文中的操作人）。
 */
public class IdempotencyFilter extends OncePerRequestFilter {

    public static final String HEADER = "Idempotency-Key";
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final Duration TTL = Duration.ofHours(24);

    private final IdempotencyStore store;
    private final List<String> exemptPaths;
    private final ObjectMapper json;
    private final AntPathMatcher matcher = new AntPathMatcher();

    public IdempotencyFilter(IdempotencyStore store, List<String> exemptPaths, ObjectMapper json) {
        this.store = store;
        this.exemptPaths = List.copyOf(exemptPaths);
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        Optional<BasiraContext> ctx = ContextHolder.current();
        if (!WRITE_METHODS.contains(req.getMethod()) || ctx.isEmpty()
                || exemptPaths.stream().anyMatch(p -> matcher.match(p, path))) {
            chain.doFilter(req, resp);
            return;
        }
        String key = req.getHeader(HEADER);
        if (key == null || key.isBlank() || key.length() > 128) {
            error(req, resp, SdkErrors.IDEMPOTENCY_KEY_REQUIRED, ctx.get());
            return;
        }
        String storeKey = "idem:" + ctx.get().actorId() + ":" + req.getMethod() + ":" + path + ":" + key;
        if (!store.tryStart(storeKey, TTL)) {
            Optional<IdempotencyStore.StoredResponse> done = store.completed(storeKey);
            if (done.isEmpty()) {
                error(req, resp, SdkErrors.IDEMPOTENCY_IN_PROGRESS, ctx.get());
                return;
            }
            resp.setStatus(done.get().status());
            if (done.get().contentType() != null) {
                resp.setContentType(done.get().contentType());
            }
            resp.setHeader("Idempotent-Replayed", "true");
            resp.getOutputStream().write(done.get().body());
            return;
        }
        ContentCachingResponseWrapper wrapper = new ContentCachingResponseWrapper(resp);
        try {
            chain.doFilter(req, wrapper);
        } catch (IOException | ServletException | RuntimeException e) {
            store.release(storeKey);
            throw e;
        }
        if (wrapper.getStatus() >= 500) {
            store.release(storeKey);
        } else {
            store.complete(storeKey, new IdempotencyStore.StoredResponse(wrapper.getStatus(), wrapper.getContentType(),
                    wrapper.getContentAsByteArray()), TTL);
        }
        wrapper.copyBodyToResponse();
    }

    private void error(HttpServletRequest req, HttpServletResponse resp, ErrorCode code, BasiraContext ctx)
            throws IOException {
        resp.setStatus(code.httpStatus());
        resp.setContentType("application/json;charset=UTF-8");
        String message = ErrorMessages.shared().message(code, GlobalExceptionHandler.language(req));
        json.writeValue(resp.getOutputStream(), new ApiResponse<>(code.code(), message, null, ctx.traceId()));
    }
}
