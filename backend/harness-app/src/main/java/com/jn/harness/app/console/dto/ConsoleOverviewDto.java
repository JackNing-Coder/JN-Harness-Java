package com.jn.harness.app.console.dto;

import java.util.List;

/**
 * 控制台概览：当前 profile、上下文旅户/用户/角色、演示租户、服务令牌开关与演示数据初始化状态，
 * 以及八大能力域的关键实体计数摘要。响应不包含任何明文密钥或一次性凭据。
 */
public record ConsoleOverviewDto(
        String profile,
        String tenantId,
        String userId,
        String role,
        String demoTenant,
        boolean serviceTokenEnabled,
        boolean demoSeeded,
        List<String> capabilities,
        int agentCount,
        int executionCount,
        int sessionCount,
        int toolCount,
        int executableToolCount,
        int planOnlyToolCount,
        int approvalCount,
        int pendingApprovalCount,
        int decisionCount,
        int credentialCount,
        int keyCount,
        int enabledKeyCount,
        long memoryCount,
        MemoryCountsDto memoryCounts,
        int documentCount,
        int datasetCount,
        int evaluationTaskCount,
        int alertCount,
        int protocolEnabledCount,
        int a2aTaskCount,
        int a2aChainCount,
        int aguiRunCount,
        int aguiPendingApprovalCount,
        int sseConnections,
        int traceCount) {

    public ConsoleOverviewDto {
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
    }
}
