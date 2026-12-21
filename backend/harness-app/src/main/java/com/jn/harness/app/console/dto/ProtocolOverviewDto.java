package com.jn.harness.app.console.dto;

import java.util.List;

/** 协议适配总览：已启用协议、MCP 工具数、A2A 任务/链计数、AG-UI 运行摘要与 SSE 连接数。 */
public record ProtocolOverviewDto(
        String tenantId,
        List<String> enabledProtocols,
        String mcpEndpoint,
        String mcpProtocolVersion,
        int mcpToolCount,
        int a2aAgentCount,
        int a2aTaskCount,
        int a2aChainCount,
        int aguiRunCount,
        int aguiPendingApprovalCount,
        int sseActiveSubscribers,
        int sseTenantConnections) {

    public ProtocolOverviewDto {
        enabledProtocols = enabledProtocols == null ? List.of() : List.copyOf(enabledProtocols);
    }
}
