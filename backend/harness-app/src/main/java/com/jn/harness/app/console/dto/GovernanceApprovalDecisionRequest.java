package com.jn.harness.app.console.dto;

/** 人工审批任务批准/拒绝请求：审批人缺省取当前请求用户。 */
public record GovernanceApprovalDecisionRequest(String approver) {
}
