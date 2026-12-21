package com.jn.harness.app.console.dto;

/** 创建演示会话请求：sessionId/agentId/userId 均可省略，省略时由服务端生成或取请求上下文默认值。 */
public record SessionCreateRequest(String sessionId, String agentId, String userId) {
}
