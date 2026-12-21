package com.jn.harness.protocol.mcp;

import com.jn.harness.agent.events.ExecutionEventStream;
import com.jn.harness.agent.tools.AgentTool;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.event.AgentEvent;
import com.jn.harness.common.event.AgentEventType;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.governance.gateway.DownstreamContext;
import com.jn.harness.governance.model.Guardrails;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.observability.audit.AuditService;
import com.jn.harness.observability.trace.Tracer;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * MCP 工具导入器：把外部 MCP 服务工具按显式风险等级与九元护栏注册到 Agent 工具注册表；
 * 外部调用超时或失败时包装为结构化工具观察结果返回（不抛出、不阻塞 Agent），
 * 同时记录 MCP 客户端失败事件与审计记录。
 */
public class McpToolImporter {

    public static final String CATEGORY_MCP_CLIENT_FAILURE = "MCP_CLIENT_FAILURE";

    private final McpClient client;
    private final AgentToolRegistry registry;
    private final ExecutionEventStream events;
    private final AuditService audit;
    private final Duration callTimeout;
    private final Tracer tracer;

    public McpToolImporter(McpClient client, AgentToolRegistry registry) {
        this(client, registry, null, null, ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT, null);
    }

    public McpToolImporter(McpClient client, AgentToolRegistry registry, ExecutionEventStream events,
                           AuditService audit, Duration callTimeout) {
        this(client, registry, events, audit, callTimeout, null);
    }

    public McpToolImporter(McpClient client, AgentToolRegistry registry, ExecutionEventStream events,
                           AuditService audit, Duration callTimeout, Tracer tracer) {
        if (client == null || registry == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP 工具导入器缺少客户端或工具注册表");
        }
        this.client = client;
        this.registry = registry;
        this.events = events;
        this.audit = audit;
        this.callTimeout = callTimeout == null || callTimeout.isZero() || callTimeout.isNegative()
                ? ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT : callTimeout;
        this.tracer = tracer;
    }

    /** 导入为全局工具（所有租户可见，仍受治理可见性裁剪约束）。 */
    public List<ToolDefinition> importTools(McpClientTransport transport, List<ImportedToolSpec> specs) {
        return doImport(null, transport, specs);
    }

    /** 导入为租户作用域工具：仅指定租户的 Agent 可发现与调用。 */
    public List<ToolDefinition> importToolsForTenant(String tenantId, McpClientTransport transport,
                                                     List<ImportedToolSpec> specs) {
        if (tenantId == null || tenantId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "租户作用域 MCP 工具导入缺少租户标识");
        }
        return doImport(tenantId, transport, specs);
    }

    private List<ToolDefinition> doImport(String tenantId, McpClientTransport transport,
                                          List<ImportedToolSpec> specs) {
        if (transport == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP 工具导入缺少传输通道");
        }
        if (specs == null || specs.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP 工具导入缺少工具规格");
        }
        List<ToolDefinition> registered = new ArrayList<>();
        for (ImportedToolSpec spec : specs) {
            validate(spec);
            Guardrails guardrails = Guardrails.of(spec.guardrails());
            ToolDefinition definition = new ToolDefinition(
                    spec.toolId(),
                    spec.name() == null || spec.name().isBlank() ? spec.remoteToolName() : spec.name(),
                    spec.description() == null ? "" : spec.description(),
                    spec.inputSchema(),
                    spec.riskLevel(),
                    guardrails,
                    spec.resourceScope(),
                    true);
            AgentTool handler = (arguments, context) -> invokeRemote(transport, spec, arguments, context);
            ToolDefinition result = tenantId == null
                    ? registry.register(definition, handler)
                    : registry.registerForTenant(tenantId, definition, handler);
            registered.add(result);
        }
        return List.copyOf(registered);
    }

    private static void validate(ImportedToolSpec spec) {
        if (spec == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "导入外部工具规格不能为空");
        }
        if (spec.remoteToolName() == null || spec.remoteToolName().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "导入外部工具缺少远端工具名",
                    Map.of("toolId", spec.toolId() == null ? "unknown" : spec.toolId()));
        }
        if (spec.toolId() == null || spec.toolId().isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "导入外部工具缺少本地工具标识", Map.of("remoteTool", spec.remoteToolName()));
        }
        if (spec.riskLevel() == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "导入外部工具必须标注风险等级: " + spec.toolId(), Map.of("toolId", spec.toolId()));
        }
        List<String> missing = Guardrails.of(spec.guardrails()).missingRequiredFields();
        if (!missing.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("toolId", spec.toolId());
            details.put("missingFields", missing);
            throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                    "导入外部工具缺少护栏标注: " + spec.toolId() + " 缺失字段 " + missing, details);
        }
    }

    private Object invokeRemote(McpClientTransport transport, ImportedToolSpec spec,
                                Map<String, Object> arguments, DownstreamContext context) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        String traceId = context == null ? null : context.traceId();
        if (traceId == null || traceId.isBlank()) {
            traceId = TraceContext.currentTraceId();
        }
        Tracer.SpanHandle mcpSpan = null;
        if (tracer != null && traceId != null && !traceId.isBlank()) {
            mcpSpan = tracer.startChild(Tracer.SPAN_MCP_CALL, traceId, tracer.currentSpanId(),
                    context == null ? null : context.tenantId(),
                    context == null ? null : context.executionId(),
                    context == null ? null : context.agentId());
            mcpSpan.attribute("toolId", spec.toolId()).attribute("remoteTool", spec.remoteToolName());
        }
        try {
            McpRemoteToolResult result = client.callTool(transport, spec.remoteToolName(), args,
                    callTimeout, traceId, mcpSpan == null ? null : mcpSpan.spanId());
            if (mcpSpan != null) {
                mcpSpan.attribute("success", result.success());
                if (!result.success()) {
                    mcpSpan.error(result.errorCode() + ": " + result.message());
                }
            }
            if (result.success()) {
                Map<String, Object> observation = baseObservation(spec, context, true);
                observation.put("content", result.text() == null ? "" : result.text());
                if (result.structuredContent() != null) {
                    observation.put("structuredContent", result.structuredContent());
                }
                return observation;
            }
            return failureObservation(spec, result.errorCode(), result.message(), context, null);
        } catch (HarnessException ex) {
            if (mcpSpan != null) {
                mcpSpan.error(ex.getMessage());
            }
            String message = ex.getMessage() == null ? ex.errorCode().defaultMessage() : ex.getMessage();
            return failureObservation(spec, ex.errorCode().name(), message, context, ex.details());
        } catch (RuntimeException ex) {
            if (mcpSpan != null) {
                mcpSpan.error(ex.getMessage());
            }
            String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            return failureObservation(spec, ErrorCode.INTERNAL_ERROR.name(), message, context, null);
        } finally {
            if (mcpSpan != null) {
                mcpSpan.close();
            }
        }
    }

    private Map<String, Object> failureObservation(ImportedToolSpec spec, String errorCode, String message,
                                                   DownstreamContext context, Map<String, Object> details) {
        Map<String, Object> observation = baseObservation(spec, context, false);
        String code = errorCode == null || errorCode.isBlank() ? "MCP_CLIENT_ERROR" : errorCode;
        String safeMessage = message == null ? "" : message;
        observation.put("errorCode", code);
        observation.put("message", safeMessage);
        if (details != null && !details.isEmpty()) {
            Map<String, Object> clean = new LinkedHashMap<>();
            details.forEach((key, value) -> {
                if (key != null && value != null) {
                    clean.put(key, value);
                }
            });
            if (!clean.isEmpty()) {
                observation.put("details", clean);
            }
        }
        recordFailure(spec, code, safeMessage, context);
        return observation;
    }

    private Map<String, Object> baseObservation(ImportedToolSpec spec, DownstreamContext context,
                                                boolean success) {
        Map<String, Object> observation = new LinkedHashMap<>();
        observation.put("success", success);
        observation.put("source", "MCP_CLIENT");
        observation.put("toolId", spec.toolId());
        observation.put("remoteTool", spec.remoteToolName());
        if (context != null) {
            putIfPresent(observation, "executionId", context.executionId());
            putIfPresent(observation, "traceId", context.traceId());
            putIfPresent(observation, "tenantId", context.tenantId());
            putIfPresent(observation, "agentId", context.agentId());
        }
        return observation;
    }

    private void recordFailure(ImportedToolSpec spec, String errorCode, String message,
                               DownstreamContext context) {
        if (events != null && context != null && context.executionId() != null
                && !context.executionId().isBlank()) {
            try {
                AgentEvent.Builder builder = AgentEvent.builder()
                        .executionId(context.executionId())
                        .sessionId(context.chainId())
                        .tenantId(context.tenantId())
                        .agentId(context.agentId())
                        .traceId(context.traceId())
                        .type(AgentEventType.ERROR);
                builder.payload("stage", "MCP_CLIENT");
                builder.payload("toolId", spec.toolId());
                builder.payload("remoteTool", spec.remoteToolName());
                builder.payload("errorCode", errorCode);
                builder.payload("message", message);
                events.publish(builder.build());
            } catch (RuntimeException ignored) {
                // 失败事件记录不影响工具观察结果返回与 Agent 继续执行
            }
        }
        if (audit != null && context != null) {
            try {
                Map<String, Object> detail = new LinkedHashMap<>();
                putIfPresent(detail, "toolId", spec.toolId());
                putIfPresent(detail, "remoteTool", spec.remoteToolName());
                putIfPresent(detail, "errorCode", errorCode);
                putIfPresent(detail, "message", message);
                putIfPresent(detail, "executionId", context.executionId());
                audit.appendSimple(context.executionId(), context.tenantId(), context.userId(),
                        context.agentId(), CATEGORY_MCP_CLIENT_FAILURE,
                        "MCP 外部工具调用失败: " + spec.toolId(), detail);
            } catch (RuntimeException ignored) {
                // 审计失败不影响工具观察结果返回
            }
        }
    }

    private static void putIfPresent(Map<String, Object> target, String key, Object value) {
        if (key != null && value != null) {
            target.put(key, value);
        }
    }
}
