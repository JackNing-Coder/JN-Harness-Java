package com.jn.harness.app.console.dto;

import com.jn.harness.governance.approval.ApprovalStatus;
import com.jn.harness.governance.approval.ApprovalTask;

import java.time.Instant;
import java.util.Map;

/** 人工审批任务视图：绑定执行/租户/Agent/工具与参数快照，状态口径为当前生效状态。 */
public record GovernanceApprovalDto(
        String taskId,
        String executionId,
        String tenantId,
        String agentId,
        String toolId,
        Map<String, Object> params,
        String reason,
        Instant createdAt,
        Instant expiresAt,
        String status,
        String approver,
        Instant resolvedAt) {

    public static GovernanceApprovalDto from(ApprovalTask task, ApprovalStatus status) {
        if (task == null) {
            return null;
        }
        ApprovalStatus effective = status == null ? task.status() : status;
        return new GovernanceApprovalDto(
                task.taskId(),
                task.executionId(),
                task.tenantId(),
                task.agentId(),
                task.toolId(),
                task.params(),
                task.reason(),
                task.createdAt(),
                task.expiresAt(),
                effective == null ? null : effective.name(),
                task.approver(),
                task.resolvedAt());
    }

    public static GovernanceApprovalDto from(ApprovalTask task) {
        return from(task, null);
    }
}
