package com.jn.harness.app.console.dto;

import com.jn.harness.protocol.a2a.A2ATask;

import java.util.Set;

/** A2A 任务快照：来源/目标 Agent、链路标识、衰减后权限预算、状态与失败节点信息。 */
public record ProtocolA2ATaskDto(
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
        String status,
        String input,
        String result,
        String failureNode,
        String failureReason,
        String errorCode,
        long createdAtMillis,
        long finishedAtMillis) {

    public static ProtocolA2ATaskDto from(A2ATask task) {
        if (task == null) {
            return null;
        }
        return new ProtocolA2ATaskDto(
                task.taskId(),
                task.chainId(),
                task.parentTaskId(),
                task.sourceAgentId(),
                task.targetAgentId(),
                task.tenantId(),
                task.userId(),
                task.traceId(),
                task.executionId(),
                task.depth(),
                task.budget(),
                task.permissions(),
                task.allowedTools(),
                task.status() == null ? null : task.status().name(),
                task.input(),
                task.result(),
                task.failureNode(),
                task.failureReason(),
                task.errorCode(),
                task.createdAtMillis(),
                task.finishedAtMillis());
    }
}
