package com.jn.harness.app.console.dto;

/** AG-UI 审批演示运行句柄：返回执行标识、Agent 与会话信息，审批任务标识由事件流 approval.waiting 事件给出。 */
public record ProtocolAgUiApprovalDto(
        String executionId,
        String agentId,
        String sessionId,
        String traceId,
        String tenantId,
        String status) {
}
