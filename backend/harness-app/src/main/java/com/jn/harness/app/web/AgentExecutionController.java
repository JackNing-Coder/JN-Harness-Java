package com.jn.harness.app.web;

import com.jn.harness.agent.execution.AgentRuntimeService;
import com.jn.harness.agent.loop.AgentRequest;
import com.jn.harness.agent.loop.AgentResult;
import com.jn.harness.agent.loop.AgentStep;
import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.trace.TraceContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Agent 执行 REST 入口：提交任务、查询执行详情（含轨迹与事件）与查询事件列表。
 * 租户、用户与 trace 标识统一取自 TraceFilter 注入的请求属性或同名请求头，
 * 所有查询强制按租户隔离，跨租户访问与记录不存在统一返回 404。
 */
@RestController
@RequestMapping("/api/agents/executions")
public class AgentExecutionController {

    private final AgentRuntimeService runtimeService;

    public AgentExecutionController(AgentRuntimeService runtimeService) {
        this.runtimeService = runtimeService;
    }

    @PostMapping
    public AgentExecutionResponse submit(@RequestBody(required = false) SubmitExecutionRequest body,
                                         HttpServletRequest http) {
        String tenantId = requireTenant(http);
        String traceId = resolveTrace(http);
        String userId = resolveUser(http);
        if (body == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "请求体不能为空",
                    Map.of("field", "body"));
        }
        AgentRequest.Builder builder = AgentRequest.builder()
                .tenantId(tenantId)
                .userId(userId)
                .agentId(body.agentId())
                .input(body.input())
                .traceId(traceId)
                .role(parseRole(body.role()));
        if (body.sessionId() != null && !body.sessionId().isBlank()) {
            builder.sessionId(body.sessionId());
        }
        if (body.executionId() != null && !body.executionId().isBlank()) {
            builder.executionId(body.executionId());
        }
        if (body.maxIterations() != null) {
            builder.maxIterations(body.maxIterations());
        }
        if (body.tokenBudget() != null) {
            builder.tokenBudget(body.tokenBudget());
        }
        if (body.timeoutMs() != null) {
            builder.timeout(Duration.ofMillis(body.timeoutMs()));
        }
        AgentResult result = runtimeService.execute(builder.build());
        return AgentExecutionResponse.from(result);
    }

    @GetMapping("/{executionId}")
    public AgentExecutionResponse detail(@PathVariable String executionId, HttpServletRequest http) {
        String tenantId = requireTenant(http);
        AgentResult result = runtimeService.findExecution(tenantId, executionId)
                .orElseThrow(() -> notFound(tenantId, executionId));
        return AgentExecutionResponse.from(result);
    }

    @GetMapping("/{executionId}/events")
    public Map<String, Object> events(@PathVariable String executionId, HttpServletRequest http) {
        String tenantId = requireTenant(http);
        List<AgentEvent> events = runtimeService.eventsForTenant(tenantId, executionId)
                .orElseThrow(() -> notFound(tenantId, executionId));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("executionId", executionId);
        response.put("events", events.stream().map(AgentEventView::from).toList());
        return response;
    }

    private static HarnessException notFound(String tenantId, String executionId) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("executionId", executionId);
        details.put("tenantId", tenantId);
        return new HarnessException(ErrorCode.NOT_FOUND, "执行记录不存在: " + executionId, details);
    }

    private static String requireTenant(HttpServletRequest http) {
        String tenantId = resolveAttribute(http, TraceFilter.ATTR_TENANT_ID, TraceFilter.HEADER_TENANT_ID);
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "缺少租户标识请求头 " + TraceFilter.HEADER_TENANT_ID,
                    Map.of("header", TraceFilter.HEADER_TENANT_ID));
        }
        return tenantId;
    }

    private static String resolveUser(HttpServletRequest http) {
        String userId = resolveAttribute(http, TraceFilter.ATTR_USER_ID, TraceFilter.HEADER_USER_ID);
        return userId == null || userId.isBlank() ? "anonymous" : userId;
    }

    private static String resolveTrace(HttpServletRequest http) {
        String traceId = resolveAttribute(http, TraceFilter.ATTR_TRACE_ID, TraceFilter.HEADER_TRACE_ID);
        return traceId == null || traceId.isBlank() ? TraceContext.currentOrNew() : traceId;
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

    /** 执行提交请求体。 */
    public record SubmitExecutionRequest(
            String agentId,
            String input,
            String sessionId,
            String executionId,
            Integer maxIterations,
            Integer tokenBudget,
            Long timeoutMs,
            String role) {
    }

    /** 执行详情响应：终止状态、结论、token 统计、诊断信息、执行轨迹与结构化事件。 */
    public record AgentExecutionResponse(
            String executionId,
            String sessionId,
            String tenantId,
            String agentId,
            String traceId,
            String status,
            String terminationReason,
            String conclusion,
            int iterations,
            int inputTokens,
            int outputTokens,
            int totalTokens,
            String errorCode,
            String errorMessage,
            Instant startedAt,
            Instant finishedAt,
            long elapsedMs,
            List<AgentStep> trace,
            List<AgentEventView> events) {

        public static AgentExecutionResponse from(AgentResult result) {
            return new AgentExecutionResponse(
                    result.executionId(),
                    result.sessionId(),
                    result.tenantId(),
                    result.agentId(),
                    result.traceId(),
                    result.status() == null ? null : result.status().name(),
                    result.terminationReason(),
                    result.conclusion(),
                    result.iterations(),
                    result.inputTokens(),
                    result.outputTokens(),
                    result.totalTokens(),
                    result.errorCode(),
                    result.errorMessage(),
                    result.startedAt(),
                    result.finishedAt(),
                    result.elapsedMillis(),
                    result.trace(),
                    result.events().stream().map(AgentEventView::from).toList());
        }
    }

    /** 结构化事件视图：显式映射事件字段以稳定输出 JSON。 */
    public record AgentEventView(
            long seq,
            String executionId,
            String sessionId,
            String tenantId,
            String agentId,
            String traceId,
            String type,
            Instant timestamp,
            Map<String, Object> payload) {

        public static AgentEventView from(AgentEvent event) {
            return new AgentEventView(
                    event.seq(),
                    event.executionId(),
                    event.sessionId(),
                    event.tenantId(),
                    event.agentId(),
                    event.traceId(),
                    event.type() == null ? null : event.type().name(),
                    event.timestamp(),
                    event.payload());
        }
    }
}
