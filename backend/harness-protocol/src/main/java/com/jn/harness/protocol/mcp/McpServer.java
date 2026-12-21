package com.jn.harness.protocol.mcp;

import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.governance.gateway.ToolExecutionOutcome;
import com.jn.harness.governance.model.DecideRequest;
import com.jn.harness.governance.model.DecisionContext;
import com.jn.harness.governance.model.Effect;
import com.jn.harness.governance.model.Subject;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.governance.model.ToolObject;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * MCP Server：以 JSON-RPC over HTTP/SSE 暴露工具发现与调用。
 * 工具列表经治理门面做可见性裁剪（L3 与停用工具不暴露），调用经执行网关复用八环鉴权、
 * 凭据核销与风险属性，拒绝/未注册/停用/审批/超时统一返回标准 MCP 错误对象且不执行工具。
 */
public class McpServer {

    public static final String PROTOCOL_VERSION = "2024-11-05";
    public static final String SERVER_NAME = "jn-harness-mcp";

    private final AgentToolRegistry registry;
    private final ProtocolCallGuard guard;
    private final Duration callTimeout;
    private final Tracer tracer;

    public McpServer(AgentToolRegistry registry) {
        this(registry, new ProtocolCallGuard("mcp-server"), ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT, null);
    }

    public McpServer(AgentToolRegistry registry, ProtocolCallGuard guard, Duration callTimeout) {
        this(registry, guard, callTimeout, null);
    }

    public McpServer(AgentToolRegistry registry, ProtocolCallGuard guard, Duration callTimeout, Tracer tracer) {
        if (registry == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP Server 缺少工具注册表");
        }
        this.registry = registry;
        this.guard = guard == null ? new ProtocolCallGuard("mcp-server") : guard;
        this.callTimeout = callTimeout == null || callTimeout.isZero() || callTimeout.isNegative()
                ? ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT : callTimeout;
        this.tracer = tracer;
    }

    public AgentToolRegistry registry() {
        return registry;
    }

    /** 处理原始 JSON-RPC 文本：解析失败返回标准 -32700 错误，任何异常均转为响应对象不向外抛出。 */
    public Map<String, Object> handleJson(String rawJson, McpRequestContext context) {
        return handleJson(rawJson, context, callTimeout);
    }

    public Map<String, Object> handleJson(String rawJson, McpRequestContext context, Duration timeout) {
        Object id = null;
        try {
            if (rawJson == null || rawJson.isBlank()) {
                return errorResponse(null, McpErrorCodes.INVALID_REQUEST, "空请求", Map.of());
            }
            Map<String, Object> request;
            try {
                request = JsonUtils.toMap(rawJson);
            } catch (RuntimeException ex) {
                return errorResponse(null, McpErrorCodes.PARSE_ERROR,
                        "JSON 解析失败: " + safeMessage(ex), Map.of());
            }
            if (request != null) {
                id = request.get("id");
            }
            return handle(request, context, timeout);
        } catch (RuntimeException ex) {
            return errorResponse(id, McpErrorCodes.INTERNAL_ERROR,
                    "MCP 服务内部错误: " + safeMessage(ex), Map.of());
        }
    }

    /** 处理 JSON-RPC 请求对象，返回标准响应对象。 */
    public Map<String, Object> handle(Map<String, Object> request, McpRequestContext context) {
        return handle(request, context, callTimeout);
    }

    public Map<String, Object> handle(Map<String, Object> request, McpRequestContext context, Duration timeout) {
        Object id = request == null ? null : request.get("id");
        try {
            if (request == null) {
                return errorResponse(null, McpErrorCodes.INVALID_REQUEST, "请求不能为空", Map.of());
            }
            if (context == null) {
                return errorResponse(id, McpErrorCodes.INVALID_REQUEST, "缺少 MCP 请求上下文", Map.of());
            }
            Object jsonrpc = request.get("jsonrpc");
            if (jsonrpc != null && !"2.0".equals(jsonrpc)) {
                return errorResponse(id, McpErrorCodes.INVALID_REQUEST,
                        "不支持的 JSON-RPC 版本: " + jsonrpc, Map.of());
            }
            Object methodObj = request.get("method");
            if (!(methodObj instanceof String method) || method.isBlank()) {
                return errorResponse(id, McpErrorCodes.INVALID_REQUEST, "缺少方法名", Map.of());
            }
            Map<String, Object> params = Map.of();
            Object paramsObj = request.get("params");
            if (paramsObj != null) {
                if (!(paramsObj instanceof Map<?, ?>)) {
                    return errorResponse(id, McpErrorCodes.INVALID_PARAMS, "params 必须为对象", Map.of());
                }
                params = JsonUtils.toMap(paramsObj);
            }
            Duration effectiveTimeout = timeout == null || timeout.isZero() || timeout.isNegative()
                    ? callTimeout : timeout;
            McpRequestContext effectiveContext = propagateContext(context, params);
            String parentSpanId = traceParentSpanId(params);
            return switch (method) {
                case "initialize" -> resultResponse(id, initializeResult());
                case "ping", "notifications/initialized" -> resultResponse(id, Map.of());
                case "tools/list" -> resultResponse(id, listToolsResult(effectiveContext));
                case "tools/call" -> callTool(id, params, effectiveContext, effectiveTimeout, parentSpanId);
                default -> errorResponse(id, McpErrorCodes.METHOD_NOT_FOUND,
                        "未知的 MCP 方法: " + method, Map.of("method", method));
            };
        } catch (HarnessException ex) {
            return errorResponse(id, McpErrorCodes.fromErrorCode(ex.errorCode()), safeMessage(ex),
                    harnessData(ex, null));
        } catch (RuntimeException ex) {
            return errorResponse(id, McpErrorCodes.INTERNAL_ERROR,
                    "MCP 服务内部错误: " + safeMessage(ex), Map.of());
        }
    }

    private Map<String, Object> initializeResult() {
        Map<String, Object> toolsCapability = new LinkedHashMap<>();
        toolsCapability.put("listChanged", false);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", PROTOCOL_VERSION);
        result.put("capabilities", Map.of("tools", toolsCapability));
        result.put("serverInfo", Map.of("name", SERVER_NAME, "version", "1.0.0"));
        return result;
    }

    private Map<String, Object> listToolsResult(McpRequestContext context) {
        Subject subject = context.subject();
        List<ToolDefinition> visible = registry.facade().visibleTools(subject, context.traceId(),
                context.executionId());
        List<Map<String, Object>> tools = new ArrayList<>();
        for (ToolDefinition definition : visible) {
            Optional<AgentToolRegistry.Entry> entry = registry.find(definition.toolId());
            if (entry.isEmpty()
                    || !AgentToolRegistry.isTenantOwned(entry.get(), context.tenantId())) {
                continue;
            }
            if (!context.isToolAllowed(definition.toolId())) {
                continue;
            }
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", definition.toolId());
            tool.put("title", definition.name() == null ? definition.toolId() : definition.name());
            tool.put("description", definition.description() == null ? "" : definition.description());
            tool.put("inputSchema", definition.inputSchema());
            tool.put("riskLevel", definition.riskLevel() == null ? "L0" : definition.riskLevel().name());
            tool.put("resourceScope", definition.resourceScope());
            tools.add(tool);
        }
        tools.sort(Comparator.comparing(tool -> String.valueOf(tool.get("name"))));
        return Map.of("tools", List.copyOf(tools));
    }

    private Map<String, Object> callTool(Object id, Map<String, Object> params, McpRequestContext context,
                                         Duration timeout, String parentSpanId) {
        Object nameObj = params.get("name");
        if (!(nameObj instanceof String name) || name.isBlank()) {
            return errorResponse(id, McpErrorCodes.INVALID_PARAMS, "tools/call 缺少工具名称", Map.of());
        }
        Map<String, Object> arguments = Map.of();
        Object argsObj = params.get("arguments");
        if (argsObj != null) {
            if (!(argsObj instanceof Map<?, ?>)) {
                return errorResponse(id, McpErrorCodes.INVALID_PARAMS, "arguments 必须为对象",
                        Map.of("toolId", name));
            }
            arguments = JsonUtils.toMap(argsObj);
        }

        Optional<AgentToolRegistry.Entry> entryOpt = registry.find(name);
        if (entryOpt.isEmpty()
                || !AgentToolRegistry.isTenantOwned(entryOpt.get(), context.tenantId())) {
            return errorResponse(id, McpErrorCodes.TOOL_NOT_REGISTERED,
                    "工具不存在或当前租户不可用: " + name,
                    harnessData(ErrorCode.TOOL_NOT_REGISTERED, name));
        }
        if (registry.isPlanOnly(name)) {
            return errorResponse(id, McpErrorCodes.TOOL_L3_FORBIDDEN,
                    "L3 高危工具仅计划输出，禁止执行: " + name,
                    harnessData(ErrorCode.TOOL_L3_FORBIDDEN, name));
        }
        Optional<ToolDefinition> currentOpt = registry.currentDefinition(name);
        if (currentOpt.isEmpty()) {
            return errorResponse(id, McpErrorCodes.TOOL_NOT_REGISTERED,
                    "工具不存在或未注册: " + name,
                    harnessData(ErrorCode.TOOL_NOT_REGISTERED, name));
        }
        ToolDefinition current = currentOpt.get();
        if (!current.enabled()) {
            return errorResponse(id, McpErrorCodes.TOOL_DISABLED,
                    "工具已停用，禁止调用: " + name,
                    harnessData(ErrorCode.TOOL_DISABLED, name));
        }
        if (!context.isToolAllowed(name)) {
            return errorResponse(id, McpErrorCodes.FORBIDDEN,
                    "工具不在当前执行允许的工具集合内: " + name,
                    harnessData(ErrorCode.FORBIDDEN, name));
        }

        DecideRequest decideRequest = new DecideRequest(context.subject(), ToolObject.of(name, arguments),
                DecisionContext.standard(), context.traceId(), context.executionId());
        ToolExecutionOutcome outcome;
        try {
            outcome = guard.call("MCP", "tools/call:" + name, timeout, () -> {
                if (tracer == null) {
                    return registry.gateway().execute(decideRequest);
                }
                String spanParent = parentSpanId == null || parentSpanId.isBlank()
                        ? tracer.currentSpanId() : parentSpanId;
                try (Tracer.SpanHandle span = tracer.startChild(Tracer.SPAN_MCP_SERVER, context.traceId(),
                        spanParent, context.tenantId(), context.executionId(), context.agentId())) {
                    span.attribute("toolId", name);
                    try {
                        ToolExecutionOutcome inner = registry.gateway().execute(decideRequest);
                        span.attribute("effect", inner.effect() == null ? "UNKNOWN" : inner.effect().name());
                        return inner;
                    } catch (RuntimeException ex) {
                        span.error(ex.getMessage());
                        throw ex;
                    }
                }
            });
        } catch (HarnessException ex) {
            return errorResponse(id, McpErrorCodes.fromErrorCode(ex.errorCode()), safeMessage(ex),
                    harnessData(ex, name));
        }
        if (outcome.effect() == Effect.REQUIRE_APPROVAL) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("toolId", name);
            data.put("harnessErrorCode", ErrorCode.APPROVAL_REQUIRED.name());
            data.put("harnessCode", ErrorCode.APPROVAL_REQUIRED.code());
            String taskId = outcome.approvalTask() != null
                    ? outcome.approvalTask().taskId()
                    : (outcome.decision() == null ? null : outcome.decision().approvalTaskId());
            if (taskId != null) {
                data.put("approvalTaskId", taskId);
            }
            if (outcome.decision() != null && outcome.decision().riskLevel() != null) {
                data.put("riskLevel", outcome.decision().riskLevel().name());
            }
            return errorResponse(id, McpErrorCodes.APPROVAL_REQUIRED, "工具调用需要人工审批", data);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", renderResult(outcome.result()))));
        if (outcome.result() instanceof Map<?, ?> resultMap) {
            result.put("structuredContent", JsonUtils.toMap(resultMap));
        }
        result.put("isError", false);
        if (outcome.decision() != null && outcome.decision().riskLevel() != null) {
            result.put("riskLevel", outcome.decision().riskLevel().name());
        }
        return resultResponse(id, result);
    }

    private static McpRequestContext propagateContext(McpRequestContext context, Map<String, Object> params) {
        Object metaObj = params == null ? null : params.get("_meta");
        if (!(metaObj instanceof Map<?, ?> meta)) {
            return context;
        }
        Object traceObj = meta.get("trace_id");
        if (!(traceObj instanceof String remoteTrace) || remoteTrace.isBlank()
                || remoteTrace.equals(context.traceId())) {
            return context;
        }
        return McpRequestContext.builder()
                .tenantId(context.tenantId())
                .userId(context.userId())
                .agentId(context.agentId())
                .role(context.role())
                .permissions(context.permissions())
                .allowedTools(context.allowedTools())
                .traceId(remoteTrace)
                .executionId(context.executionId())
                .chainId(context.chainId())
                .depth(context.depth())
                .budget(context.budget())
                .build();
    }

    private static String traceParentSpanId(Map<String, Object> params) {
        Object metaObj = params == null ? null : params.get("_meta");
        if (!(metaObj instanceof Map<?, ?> meta)) {
            return null;
        }
        Object parent = meta.get("parent_span_id");
        return parent instanceof String text && !text.isBlank() ? text : null;
    }

    private static Map<String, Object> harnessData(HarnessException ex, String toolId) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (toolId != null) {
            data.put("toolId", toolId);
        }
        data.put("harnessErrorCode", ex.errorCode().name());
        data.put("harnessCode", ex.errorCode().code());
        if (ex.details() != null) {
            ex.details().forEach((key, value) -> {
                if (key != null && value != null && !"toolId".equals(key)) {
                    data.put(key, value);
                }
            });
        }
        return data;
    }

    private static Map<String, Object> harnessData(ErrorCode code, String toolId) {
        Map<String, Object> data = new LinkedHashMap<>();
        if (toolId != null) {
            data.put("toolId", toolId);
        }
        data.put("harnessErrorCode", code.name());
        data.put("harnessCode", code.code());
        return data;
    }

    private static Map<String, Object> resultResponse(Object id, Object result) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("result", result == null ? Map.of() : result);
        return response;
    }

    private static Map<String, Object> errorResponse(Object id, int code, String message,
                                                     Map<String, Object> data) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message == null ? "" : message);
        if (data != null && !data.isEmpty()) {
            error.put("data", data);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", id);
        response.put("error", error);
        return response;
    }

    public static String renderResult(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof CharSequence text) {
            return text.toString();
        }
        if (result instanceof Map<?, ?> || result instanceof Iterable<?>) {
            return JsonUtils.toJson(result);
        }
        return String.valueOf(result);
    }

    private static String safeMessage(Throwable ex) {
        return ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
    }
}
