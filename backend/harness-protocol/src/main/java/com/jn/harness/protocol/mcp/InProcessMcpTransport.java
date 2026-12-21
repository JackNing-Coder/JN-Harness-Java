package com.jn.harness.protocol.mcp;

import com.jn.harness.common.util.JsonUtils;

import java.time.Duration;
import java.util.Map;

/** 进程内 MCP 传输：直接调用本地 McpServer，便于测试与本地工具互通。 */
public class InProcessMcpTransport implements McpClientTransport {

    private final McpServer server;
    private final McpRequestContext context;
    private final Duration timeout;

    public InProcessMcpTransport(McpServer server, McpRequestContext context) {
        this(server, context, null);
    }

    public InProcessMcpTransport(McpServer server, McpRequestContext context, Duration timeout) {
        this.server = server;
        this.context = context;
        this.timeout = timeout;
    }

    @Override
    public String send(String jsonRpcRequest) {
        Map<String, Object> response = timeout == null
                ? server.handleJson(jsonRpcRequest, context)
                : server.handleJson(jsonRpcRequest, context, timeout);
        return JsonUtils.toJson(response == null ? Map.of() : response);
    }
}
