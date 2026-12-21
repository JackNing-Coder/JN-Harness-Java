package com.jn.harness.protocol.a2a;

import java.util.Set;

/**
 * A2A 任务：记录来源/目标 Agent、租户、链路标识、衰减后的权限与预算，
 * 以及任务状态、结果与失败节点信息。
 */
public record A2ATask(
        String taskId,
        String chainId,
        String parentTaskId,
        String sourceAgentId,
        String targetAgentId,
        String tenantId,
        String userId,
        String traceId,
        String executionId,
        int depth,
        long budget,
        Set<String> permissions,
        Set<String> allowedTools,
        A2ATaskStatus status,
        String input,
        String result,
        String failureNode,
        String failureReason,
        String errorCode,
        long createdAtMillis,
        long finishedAtMillis) {

    public A2ATask {
        taskId = taskId == null ? "" : taskId;
        chainId = chainId == null ? "" : chainId;
        parentTaskId = parentTaskId;
        sourceAgentId = sourceAgentId == null ? "" : sourceAgentId;
        targetAgentId = targetAgentId == null ? "" : targetAgentId;
        tenantId = tenantId == null ? "" : tenantId;
        userId = userId == null ? "anonymous" : userId;
        traceId = traceId == null ? "" : traceId;
        executionId = executionId == null ? "" : executionId;
        depth = Math.max(0, depth);
        budget = Math.max(0, budget);
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        status = status == null ? A2ATaskStatus.SUBMITTED : status;
        input = input == null ? "" : input;
        failureNode = failureNode == null || failureNode.isBlank() ? null : failureNode;
        failureReason = failureReason == null ? null : failureReason;
        errorCode = errorCode == null || errorCode.isBlank() ? null : errorCode;
    }

    public boolean failed() {
        return status == A2ATaskStatus.FAILED;
    }

    public boolean completed() {
        return status == A2ATaskStatus.COMPLETED;
    }

    public A2ATask withCompleted(String newResult, long finishedAt) {
        return new A2ATask(taskId, chainId, parentTaskId, sourceAgentId, targetAgentId, tenantId, userId,
                traceId, executionId, depth, budget, permissions, allowedTools, A2ATaskStatus.COMPLETED,
                input, newResult, null, null, null, createdAtMillis, finishedAt);
    }

    public A2ATask withFailed(String node, String reason, String code, long finishedAt) {
        return new A2ATask(taskId, chainId, parentTaskId, sourceAgentId, targetAgentId, tenantId, userId,
                traceId, executionId, depth, budget, permissions, allowedTools, A2ATaskStatus.FAILED,
                input, result, node == null || node.isBlank() ? targetAgentId : node,
                reason == null ? "目标 Agent 执行失败" : reason, code, createdAtMillis, finishedAt);
    }
}
