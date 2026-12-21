package com.jn.harness.app.console.web;

import com.jn.harness.app.web.TraceFilter;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import jakarta.servlet.http.HttpServletRequest;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 控制台请求上下文：统一解析租户、用户、角色与 trace 标识。
 * 复用 TraceFilter 注入的请求属性，缺失租户或角色非法时抛出统一校验错误。
 */
public final class ConsoleRequestContext {

    /** 控制台演示与日志操作的审计类别。 */
    public static final String CONSOLE_ACTION = "CONSOLE_ACTION";

    public static final String HEADER_ROLE = "X-Role";
    public static final String DEFAULT_USER_ID = "anonymous";

    private final String tenantId;
    private final String userId;
    private final ActorRole role;
    private final String traceId;

    private ConsoleRequestContext(String tenantId, String userId, ActorRole role, String traceId) {
        this.tenantId = tenantId;
        this.userId = userId;
        this.role = role;
        this.traceId = traceId;
    }

    public String tenantId() {
        return tenantId;
    }

    public String userId() {
        return userId;
    }

    public ActorRole role() {
        return role;
    }

    public String traceId() {
        return traceId;
    }

    /** 从请求属性或同名请求头解析上下文。 */
    public static ConsoleRequestContext resolve(HttpServletRequest http) {
        String tenantId = resolveAttribute(http, TraceFilter.ATTR_TENANT_ID, TraceFilter.HEADER_TENANT_ID);
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "缺少租户标识请求头 " + TraceFilter.HEADER_TENANT_ID,
                    Map.of("header", TraceFilter.HEADER_TENANT_ID));
        }
        String userId = resolveAttribute(http, TraceFilter.ATTR_USER_ID, TraceFilter.HEADER_USER_ID);
        if (userId == null || userId.isBlank()) {
            userId = DEFAULT_USER_ID;
        }
        String traceId = resolveAttribute(http, TraceFilter.ATTR_TRACE_ID, TraceFilter.HEADER_TRACE_ID);
        if (traceId == null || traceId.isBlank()) {
            traceId = TraceContext.currentOrNew();
        }
        ActorRole role = parseRole(http.getHeader(HEADER_ROLE));
        return new ConsoleRequestContext(tenantId.trim(), userId.trim(), role, traceId);
    }

    /** 校验资源归属租户：不属于当前租户时统一抛出 NOT_FOUND，不暴露资源存在性。 */
    public void requireSameTenant(String resourceTenantId, String resourceName, String resourceId) {
        if (resourceTenantId == null || !resourceTenantId.equals(tenantId)) {
            throw notFound(resourceName, resourceId);
        }
    }

    /** 构造跨租户或不存在资源的统一 NOT_FOUND 异常。 */
    public static HarnessException notFound(String resourceName, String resourceId) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("resource", resourceName);
        details.put("id", resourceId);
        return new HarnessException(ErrorCode.NOT_FOUND, resourceName + "不存在: " + resourceId, details);
    }

    /** 写入控制台审计记录；detail 仅包含动作与实体标识，不带明文密钥或凭据。 */
    public AuditRecord audit(AuditService auditService, String executionId, String agentId, String summary,
                             Map<String, Object> detail) {
        Map<String, Object> safeDetail = detail == null ? Map.of() : new LinkedHashMap<>(detail);
        return auditService.appendSimple(executionId, tenantId, userId, agentId, CONSOLE_ACTION, summary, safeDetail);
    }

    private static String resolveAttribute(HttpServletRequest http, String attribute, String header) {
        Object value = http.getAttribute(attribute);
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        String headerValue = http.getHeader(header);
        return headerValue == null || headerValue.isBlank() ? null : headerValue;
    }

    private static ActorRole parseRole(String role) {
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
}
