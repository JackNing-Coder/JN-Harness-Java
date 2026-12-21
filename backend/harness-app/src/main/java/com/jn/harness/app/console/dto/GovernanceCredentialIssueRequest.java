package com.jn.harness.app.console.dto;

import java.util.Map;

/** 直接签发一次性凭据请求：工具、参数、资源 URN、执行/trace 与可选主体覆盖。 */
public record GovernanceCredentialIssueRequest(
        String toolId,
        Map<String, Object> params,
        String resourceUrn,
        String executionId,
        String traceId,
        Long ttlSeconds,
        GovernanceDecideRequest.SubjectInput subject) {
}
