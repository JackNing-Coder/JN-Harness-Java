package com.jn.harness.app.console.dto;

import java.util.Map;

/** 人工审批任务创建请求：执行、Agent、工具、参数、原因与可选有效期。 */
public record GovernanceApprovalCreateRequest(
        String executionId,
        String agentId,
        String toolId,
        Map<String, Object> params,
        String reason,
        Long ttlSeconds) {
}
