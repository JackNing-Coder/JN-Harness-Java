package com.jn.harness.app.web;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Map;

/**
 * 协议适配 REST 入口公共辅助：解析租户、用户、trace、角色与基础地址。
 * 统一沿用 TraceFilter 注入的请求属性或同名请求头，缺失租户标识时返回参数校验错误。
 */
final class ProtocolRequestSupport {

    static final String HEADER_AGENT_ID = "X-Agent-Id";
    static final String HEADER_ROLE = "X-Role";
    static final String HEADER_EXECUTION_ID = "X-Execution-Id";
    static final String HEADER_CHAIN_ID = "X-Chain-Id";
    static final String HEADER_LAST_EVENT_ID = "Last-Event-ID";

    private ProtocolRequestSupport() {
    }

    static String requireTenant(HttpServletRequest http) {
        String tenantId = resolveAttribute(http, TraceFilter.ATTR_TENANT_ID, TraceFilter.HEADER_TENANT_ID);
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "缺少租户标识请求头 " + TraceFilter.HEADER_TENANT_ID,
                    Map.of("header", TraceFilter.HEADER_TENANT_ID));
        }
        return tenantId.trim();
    }

    static String resolveUser(HttpServletRequest http) {
        String userId = resolveAttribute(http, TraceFilter.ATTR_USER_ID, TraceFilter.HEADER_USER_ID);
        return userId == null || userId.isBlank() ? "anonymous" : userId.trim();
    }

    static String resolveTrace(HttpServletRequest http) {
        String traceId = resolveAttribute(http, TraceFilter.ATTR_TRACE_ID, TraceFilter.HEADER_TRACE_ID);
        return traceId == null || traceId.isBlank() ? TraceContext.currentOrNew() : traceId.trim();
    }

    static String headerOrNull(HttpServletRequest http, String header) {
        String value = http.getHeader(header);
        return value == null || value.isBlank() ? null : value.trim();
    }

    static String resolveAttribute(HttpServletRequest http, String attribute, String header) {
        Object value = http.getAttribute(attribute);
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        String headerValue = http.getHeader(header);
        return headerValue == null || headerValue.isBlank() ? null : headerValue;
    }

    static ActorRole parseRole(String role) {
        if (role == null || role.isBlank()) {
            return ActorRole.TENANT_USER;
        }
        try {
            return ActorRole.valueOf(role.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "不支持的主体角色: " + role,
                    Map.of("field", "role"));
        }
    }

    /** 由当前请求推导对外可访问的基础地址（scheme://host[:port]），用于 Agent Card 任务端点拼接。 */
    static String resolveBaseUrl(HttpServletRequest http) {
        String scheme = http.getScheme() == null || http.getScheme().isBlank() ? "http" : http.getScheme();
        String host = http.getServerName() == null || http.getServerName().isBlank() ? "localhost" : http.getServerName();
        int port = http.getServerPort();
        boolean defaultPort = port <= 0
                || ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443);
        return defaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }
}
