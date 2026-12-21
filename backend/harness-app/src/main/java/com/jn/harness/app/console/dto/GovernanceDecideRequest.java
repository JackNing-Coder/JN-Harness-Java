package com.jn.harness.app.console.dto;

import java.util.Map;
import java.util.Set;

/** 治理判定模拟请求：工具、参数、资源 URN、执行标识与可选的主体/上下文覆盖。 */
public record GovernanceDecideRequest(
        String toolId,
        Map<String, Object> params,
        String resourceUrn,
        String executionId,
        SubjectInput subject,
        ContextInput context) {

    /** 主体覆盖输入：字段为空时沿用默认值（userId=请求用户、agentId=console-agent、role=请求角色）。 */
    public record SubjectInput(
            String userId,
            String agentId,
            String role,
            String chainId,
            Integer depth,
            Set<String> permissions,
            Set<String> allowedTools,
            Long budget) {
    }

    /** 上下文覆盖输入：字段为空时沿用 DecisionContext.standard() 的默认值。 */
    public record ContextInput(
            Boolean changeWindowFrozen,
            Boolean tainted,
            String ticketId,
            Long quotaRemaining,
            String approvalTaskId,
            String declaredAction,
            String expectedToolFingerprint) {
    }
}
