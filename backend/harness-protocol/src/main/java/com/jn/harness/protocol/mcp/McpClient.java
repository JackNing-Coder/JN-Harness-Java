package com.jn.harness.protocol.mcp;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.common.trace.TraceContext;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.protocol.support.ProtocolCallGuard;
import com.jn.harness.protocol.support.ProtocolTimeoutConfig;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** MCP 客户端：发现远端工具并调用，超时由统一协议守护施加，远端错误转换为标准失败结果。 */
public class McpClient {

    private final ProtocolCallGuard guard;
    private final Duration defaultTimeout;
    private final AtomicLong requestIds = new AtomicLong();

    public McpClient() {
        this(new ProtocolCallGuard("mcp-client"), ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT);
    }

    public McpClient(ProtocolCallGuard guard) {
        this(guard, ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT);
    }

    public McpClient(ProtocolCallGuard guard, Duration defaultTimeout) {
        this.guard = guard == null ? new ProtocolCallGuard("mcp-client") : guard;
        this.defaultTimeout = defaultTimeout == null || defaultTimeout.isZero() || defaultTimeout.isNegative()
                ? ProtocolTimeoutConfig.DEFAULT_MCP_TIMEOUT : defaultTimeout;
    }

    public Duration defaultTimeout() {
        return defaultTimeout;
    }

    public List<McpRemoteTool> listTools(McpClientTransport transport) {
        return listTools(transport, defaultTimeout);
    }

    public List<McpRemoteTool> listTools(McpClientTransport transport, Duration timeout) {
        if (transport == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP 客户端缺少传输通道");
        }
        Map<String, Object> listParams = new LinkedHashMap<>();
        putTraceMeta(listParams, TraceContext.currentTraceId(), null);
        String json = JsonUtils.toJson(request("tools/list", listParams));
        String raw = guard.call("MCP", "tools/list", timeout, () -> transport.send(json));
        Map<String, Object> response = parseResponse(raw, "tools/list");
        Object errorObj = response.get("error");
        if (errorObj instanceof Map<?, ?> errorMap) {
            String message = String.valueOf(errorMap.get("message") == null
                    ? "MCP tools/list 返回错误" : errorMap.get("message"));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("operation", "tools/list");
            if (errorMap.get("code") != null) {
                details.put("remoteCode", errorMap.get("code"));
            }
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                    "MCP tools/list 返回错误: " + message, details);
        }
        Object resultObj = response.get("result");
        if (!(resultObj instanceof Map<?, ?> resultMap)) {
            return List.of();
        }
        Object toolsObj = resultMap.get("tools");
        if (!(toolsObj instanceof List<?> toolsList)) {
            return List.of();
        }
        List<McpRemoteTool> tools = new ArrayList<>();
        for (Object item : toolsList) {
            if (!(item instanceof Map<?, ?> toolMap)) {
                continue;
            }
            Object nameObj = toolMap.get("name");
            if (!(nameObj instanceof String name) || name.isBlank()) {
                continue;
            }
            Map<String, Object> inputSchema = Map.of();
            Object schemaObj = toolMap.get("inputSchema");
            if (schemaObj instanceof Map<?, ?> schemaMap) {
                inputSchema = JsonUtils.toMap(schemaMap);
            }
            tools.add(new McpRemoteTool(name,
                    toolMap.get("title") == null ? null : String.valueOf(toolMap.get("title")),
                    toolMap.get("description") == null ? null : String.valueOf(toolMap.get("description")),
                    inputSchema));
        }
        return List.copyOf(tools);
    }

    public McpRemoteToolResult callTool(McpClientTransport transport, String toolName,
                                        Map<String, Object> arguments) {
        return callTool(transport, toolName, arguments, defaultTimeout);
    }

    public McpRemoteToolResult callTool(McpClientTransport transport, String toolName,
                                        Map<String, Object> arguments, Duration timeout) {
        return callTool(transport, toolName, arguments, timeout, TraceContext.currentTraceId(), null);
    }

    public McpRemoteToolResult callTool(McpClientTransport transport, String toolName,
                                        Map<String, Object> arguments, Duration timeout,
                                        String traceId, String parentSpanId) {
        if (transport == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP 客户端缺少传输通道");
        }
        if (toolName == null || toolName.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "MCP 客户端调用缺少工具名称");
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", toolName);
        params.put("arguments", arguments == null ? Map.of() : arguments);
        putTraceMeta(params, traceId, parentSpanId);
        String json = JsonUtils.toJson(request("tools/call", params));
        String raw = guard.call("MCP", "tools/call:" + toolName, timeout, () -> transport.send(json));
        Map<String, Object> response;
        try {
            response = parseResponse(raw, "tools/call");
        } catch (HarnessException ex) {
            return McpRemoteToolResult.failed(ex.errorCode().name(),
                    ex.getMessage() == null ? ex.errorCode().defaultMessage() : ex.getMessage());
        }
        Object errorObj = response.get("error");
        if (errorObj instanceof Map<?, ?> errorMap) {
            String message = String.valueOf(errorMap.get("message") == null
                    ? "MCP 远端返回错误" : errorMap.get("message"));
            return McpRemoteToolResult.failed(remoteErrorCode(errorMap), message);
        }
        Object resultObj = response.get("result");
        if (!(resultObj instanceof Map<?, ?> resultMap)) {
            return McpRemoteToolResult.failed("MCP_PROTOCOL_ERROR", "MCP 响应缺少 result 对象");
        }
        String text = extractText(resultMap.get("content"));
        Map<String, Object> structured = null;
        Object structuredObj = resultMap.get("structuredContent");
        if (structuredObj instanceof Map<?, ?> structuredMap) {
            structured = JsonUtils.toMap(structuredMap);
        }
        boolean isError = Boolean.TRUE.equals(resultMap.get("isError"));
        if (isError) {
            return McpRemoteToolResult.failed("MCP_TOOL_ERROR",
                    text.isBlank() ? "MCP 外部工具返回错误" : text);
        }
        return McpRemoteToolResult.succeeded(text, structured);
    }

    private static void putTraceMeta(Map<String, Object> params, String traceId, String parentSpanId) {
        String effectiveTraceId = traceId == null || traceId.isBlank()
                ? TraceContext.currentTraceId() : traceId;
        boolean hasTrace = effectiveTraceId != null && !effectiveTraceId.isBlank();
        boolean hasParent = parentSpanId != null && !parentSpanId.isBlank();
        if (!hasTrace && !hasParent) {
            return;
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        if (hasTrace) {
            meta.put("trace_id", effectiveTraceId);
        }
        if (hasParent) {
            meta.put("parent_span_id", parentSpanId);
        }
        params.put("_meta", meta);
    }

    private Map<String, Object> request(String method, Map<String, Object> params) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("jsonrpc", "2.0");
        request.put("id", "mcp-" + requestIds.incrementAndGet());
        request.put("method", method);
        request.put("params", params == null ? Map.of() : params);
        return request;
    }

    private static Map<String, Object> parseResponse(String raw, String operation) {
        if (raw == null || raw.isBlank()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("operation", operation);
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR, "MCP 响应为空: " + operation, details);
        }
        try {
            Map<String, Object> map = JsonUtils.toMap(raw);
            if (map == null) {
                throw new IllegalArgumentException("响应不是 JSON 对象");
            }
            return map;
        } catch (RuntimeException ex) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("operation", operation);
            details.put("cause", ex.getClass().getSimpleName());
            throw new HarnessException(ErrorCode.PROTOCOL_ERROR,
                    "MCP 响应解析失败(" + operation + "): " + (ex.getMessage() == null
                            ? ex.getClass().getSimpleName() : ex.getMessage()), details);
        }
    }

    private static String remoteErrorCode(Map<?, ?> errorMap) {
        Object dataObj = errorMap.get("data");
        if (dataObj instanceof Map<?, ?> dataMap) {
            Object harnessErrorCode = dataMap.get("harnessErrorCode");
            if (harnessErrorCode instanceof String code && !code.isBlank()) {
                return code;
            }
        }
        Object code = errorMap.get("code");
        return code == null ? "MCP_REMOTE_ERROR" : "MCP_ERROR_" + code;
    }

    private static String extractText(Object contentObj) {
        if (contentObj == null) {
            return "";
        }
        if (contentObj instanceof CharSequence text) {
            return text.toString();
        }
        if (!(contentObj instanceof List<?> contentList)) {
            return String.valueOf(contentObj);
        }
        List<String> parts = new ArrayList<>();
        for (Object item : contentList) {
            if (item instanceof Map<?, ?> itemMap) {
                Object text = itemMap.get("text");
                if (text != null) {
                    parts.add(String.valueOf(text));
                }
            } else if (item != null) {
                parts.add(String.valueOf(item));
            }
        }
        return String.join("\n", parts);
    }
}
