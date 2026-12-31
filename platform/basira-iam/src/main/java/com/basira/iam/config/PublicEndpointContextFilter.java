package com.basira.iam.config;

import com.basira.sdk.context.ContextHolder;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 公开接口（登录、刷新、服务令牌）没有用户令牌，认证过滤器不会设置上下文。
 * 这里补一个系统上下文，使这些接口中发出的事件（会话注销等）有来源。只作用于没有上下文的请求。
 */
@Configuration(proxyBeanMethods = false)
public class PublicEndpointContextFilter {

    @Bean
    FilterRegistrationBean<OncePerRequestFilter> iamPublicContextFilter() {
        var reg = new FilterRegistrationBean<OncePerRequestFilter>(new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest req, HttpServletResponse resp, FilterChain chain)
                    throws ServletException, IOException {
                if (ContextHolder.current().isPresent()) {
                    chain.doFilter(req, resp);
                    return;
                }
                ContextHolder.set(SystemContext.create(resp.getHeader("X-Trace-Id")));
                try {
                    chain.doFilter(req, resp);
                } finally {
                    ContextHolder.clear();
                }
            }
        });
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE + 15); // 认证过滤器之后、幂等过滤器之前
        return reg;
    }
}
