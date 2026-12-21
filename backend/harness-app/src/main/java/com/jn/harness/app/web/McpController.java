package com.jn.harness.app.web;

import com.jn.harness.common.context.ActorRole;
import com.jn.harness.common.util.JsonUtils;
import com.jn.harness.protocol.mcp.McpRequestContext;
import com.jn.harness.protocol.mcp.McpServer;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

/**
 * MCP Server JSON-RPC 入口：POST /api/protocol/mcp 承载工具发现与调用。
 * 当客户端 Accept 包含 text/event-stream 时以单帧 SSE 响应，否则返回标准 JSON-RPC 对象；
 * 请求上下文沿用 TraceFilter 的租户/用户/trace 并可由 X-Agent-Id、X-Role、X-Execution-Id 覆盖。
 */
@RestController
@RequestMapping("/api/protocol/mcp")
public class McpController {

    private static final MediaType TEXT_EVENT_STREAM_UTF8 =
            new MediaType("text", "event-stream", StandardCharsets.UTF_8);

    private final McpServer mcpServer;

    public McpController(McpServer mcpServer) {
        this.mcpServer = mcpServer;
    }

    @PostMapping
    public ResponseEntity<?> handle(@RequestBody(required = false) String rawJson,
                                    @RequestHeader(value = HttpHeaders.ACCEPT, required = false) String accept,
                                    HttpServletRequest http) {
        String tenantId = ProtocolRequestSupport.requireTenant(http);
        String userId = ProtocolRequestSupport.resolveUser(http);
        String traceId = ProtocolRequestSupport.resolveTrace(http);
        String agentId = ProtocolRequestSupport.headerOrNull(http, ProtocolRequestSupport.HEADER_AGENT_ID);
        String roleHeader = ProtocolRequestSupport.headerOrNull(http, ProtocolRequestSupport.HEADER_ROLE);
        String executionId = ProtocolRequestSupport.headerOrNull(http, ProtocolRequestSupport.HEADER_EXECUTION_ID);
        ActorRole role = ProtocolRequestSupport.parseRole(roleHeader);

        McpRequestContext.Builder builder = McpRequestContext.builder()
                .tenantId(tenantId)
                .userId(userId)
                .role(role)
                .traceId(traceId);
        if (agentId != null) {
            builder.agentId(agentId);
        }
        if (executionId != null) {
            builder.executionId(executionId);
        }
        McpRequestContext context = builder.build();

        Map<String, Object> response = mcpServer.handleJson(rawJson, context);
        if (accept != null && accept.toLowerCase(Locale.ROOT).contains("text/event-stream")) {
            String frame = "event: message\n"
                    + "data: " + JsonUtils.toJson(response) + "\n\n";
            return ResponseEntity.ok().contentType(TEXT_EVENT_STREAM_UTF8).body(frame);
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(response);
    }
}
