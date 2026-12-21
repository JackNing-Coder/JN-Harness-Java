package com.jn.harness.app.console.web;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jn.harness.app.console.config.ConsoleProperties;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.trace.TraceContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 控制台服务令牌过滤器：配置了 harness.console.service-token 时，
 * /api/console/* 请求必须携带匹配的 X-Service-Token 请求头，否则返回 401 统一错误体。
 * 预检 OPTIONS 请求直接放行，比较采用常量时间，错误响应不回显配置值；
 * 401 响应按允许来源回写 CORS 头，避免浏览器把令牌失败误判为跨域网络错误。
 */
public class ConsoleServiceTokenFilter extends OncePerRequestFilter {

    public static final String HEADER_SERVICE_TOKEN = "X-Service-Token";

    private final ConsoleProperties properties;
    private final ObjectMapper objectMapper;

    public ConsoleServiceTokenFilter(ConsoleProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!properties.serviceTokenEnabled()) {
            filterChain.doFilter(request, response);
            return;
        }
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }
        String provided = request.getHeader(HEADER_SERVICE_TOKEN);
        String expected = properties.serviceTokenValue();
        if (provided == null || !MessageDigest.isEqual(
                provided.getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8))) {
            writeUnauthorized(request, response);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private void writeUnauthorized(HttpServletRequest request, HttpServletResponse response) throws IOException {
        applyCorsHeaders(request, response);
        ErrorCode code = ErrorCode.AUTH_FAILED;
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code.code());
        error.put("errorCode", code.name());
        error.put("message", "服务令牌缺失或无效");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        body.put("traceId", TraceContext.currentOrNew());
        response.setStatus(code.httpStatus());
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(body));
    }

    /** 对允许的跨域来源回写 CORS 头，使浏览器能读取 401 统一错误体。 */
    private void applyCorsHeaders(HttpServletRequest request, HttpServletResponse response) {
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) {
            return;
        }
        String trimmed = origin.trim();
        List<String> allowedOrigins = properties.allowedOriginList();
        if (!allowedOrigins.contains(trimmed) && !allowedOrigins.contains("*")) {
            return;
        }
        response.setHeader("Access-Control-Allow-Origin", trimmed);
        response.addHeader("Vary", "Origin");
        response.setHeader("Access-Control-Expose-Headers", "X-Trace-Id");
    }
}
