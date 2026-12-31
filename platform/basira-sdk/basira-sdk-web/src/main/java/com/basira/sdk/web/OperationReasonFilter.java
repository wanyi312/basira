package com.basira.sdk.web;

import com.basira.sdk.context.OperationReason;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import org.springframework.web.filter.OncePerRequestFilter;

/** 读取请求头 {@code X-Operation-Reason}（URL 编码的操作原因），请求结束后清除。 */
public class OperationReasonFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String raw = req.getHeader(OperationReason.HEADER);
        try {
            if (raw != null) {
                try {
                    OperationReason.set(URLDecoder.decode(raw, StandardCharsets.UTF_8));
                } catch (IllegalArgumentException e) {
                    OperationReason.set(raw);
                }
            }
            chain.doFilter(req, res);
        } finally {
            OperationReason.clear();
        }
    }
}
