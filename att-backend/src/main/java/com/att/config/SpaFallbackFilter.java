package com.att.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * 前端单页应用回退：非API、无扩展名的GET请求统一交给 index.html，
 * 由前端路由处理（直接访问 /daily 等深层链接或刷新页面时不出现404）。
 */
@Component
public class SpaFallbackFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        String path = request.getRequestURI();
        boolean spaRoute = "GET".equalsIgnoreCase(request.getMethod())
            && !path.startsWith("/api")
            && !path.startsWith("/iclock")
            && !path.contains(".");
        if (spaRoute) {
            request.getRequestDispatcher("/index.html").forward(request, response);
            return;
        }
        chain.doFilter(request, response);
    }
}
