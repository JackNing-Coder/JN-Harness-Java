package com.jn.harness.protocol.mcp;

import java.util.Map;

/** 远端 MCP 工具调用结果：成功返回文本/结构化内容，失败携带协议错误码与消息。 */
public record McpRemoteToolResult(
        boolean success,
        String text,
        Map<String, Object> structuredContent,
        String errorCode,
        String message) {

    public static McpRemoteToolResult succeeded(String text, Map<String, Object> structuredContent) {
        return new McpRemoteToolResult(true, text == null ? "" : text,
                structuredContent == null ? null : Map.copyOf(structuredContent), null, null);
    }

    public static McpRemoteToolResult failed(String errorCode, String message) {
        return new McpRemoteToolResult(false, null, null,
                errorCode == null ? "MCP_REMOTE_ERROR" : errorCode,
                message == null ? "" : message);
    }
}
