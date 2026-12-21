package com.jn.harness.protocol.mcp;

/** MCP 客户端传输抽象：发送 JSON-RPC 请求文本并返回响应文本。 */
public interface McpClientTransport {

    String send(String jsonRpcRequest);
}
