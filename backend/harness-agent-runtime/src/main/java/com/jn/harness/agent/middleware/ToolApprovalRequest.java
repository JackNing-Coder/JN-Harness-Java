package com.jn.harness.agent.middleware;

import com.jn.harness.agent.loop.AgentState;
import com.jn.harness.agent.model.ToolCallRequest;

/** 工具审批拦截请求：携带当前执行状态、待审批工具调用与审批任务标识。 */
public record ToolApprovalRequest(
        AgentState state,
        ToolCallRequest call,
        String approvalTaskId,
        String reason,
        String riskLevel,
        String executionId,
        String tenantId,
        String agentId) {
}
