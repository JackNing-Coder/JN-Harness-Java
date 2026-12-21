package com.jn.harness.app.console.dto;

/** 人工审批任务核销请求：可选执行与工具覆盖，缺省沿用任务绑定值。 */
public record GovernanceApprovalConsumeRequest(
        String executionId,
        String toolId) {
}
