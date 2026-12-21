package com.jn.harness.app.console.dto;

import java.util.Map;

/** 一次性凭据核销请求：token、目标工具、参数、trace 与可选主体覆盖。 */
public record GovernanceCredentialConsumeRequest(
        String token,
        String toolId,
        Map<String, Object> params,
        String traceId,
        String executionId,
        GovernanceDecideRequest.SubjectInput subject) {
}
