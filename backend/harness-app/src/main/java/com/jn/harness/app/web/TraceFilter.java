package com.jn.harness.app.web;

import com.jn.harness.common.trace.TraceContext;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Web 入口 Trace 过滤器：接收上游 X-Trace-Id 或生成新的 trace_id，
 * 写入 TraceContext/MDC 与响应头，使请求生命周期内的日志与事件统一携带 trace_id。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceFilter extends OncePerRequestFilter {

    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    public static final String HEADER_TENANT_ID = "X-Tenant-Id";
    public static final String HEADER_USER_ID = "X-User-Id";
    public static final String ATTR_TRACE_ID = "harness.traceId";
    public static final String ATTR_TENANT_ID = "harness.tenantId";
    public static final String ATTR_USER_ID = "harness.userId";

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String traceId = request.getHeader(HEADER_TRACE_ID);
        if (traceId == null || traceId.isBlank()) {
            traceId = TraceContext.newTraceId();
        }
        String tenantId = request.getHeader(HEADER_TENANT_ID);
        String userId = request.getHeader(HEADER_USER_ID);

        request.setAttribute(ATTR_TRACE_ID, traceId);
        if (tenantId != null) {
            request.setAttribute(ATTR_TENANT_ID, tenantId);
        }
        if (userId != null) {
            request.setAttribute(ATTR_USER_ID, userId);
        }
        response.setHeader(HEADER_TRACE_ID, traceId);

        try (TraceContext.Scope ignored = TraceContext.open(traceId)) {
            TraceContext.put(TraceContext.TENANT_ID, tenantId);
            TraceContext.put("user_id", userId);
            filterChain.doFilter(request, response);
        } finally {
            MDC.remove(TraceContext.TENANT_ID);
            MDC.remove("user_id");
        }
    }
}
