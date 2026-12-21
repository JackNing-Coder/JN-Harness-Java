package com.jn.harness.app.console.dto;

import java.time.Instant;

/**
 * 一次性执行凭据签发结果：token 明文仅在本响应出现一次，
 * 后续列表与详情只返回 maskedToken 与元数据。
 */
public record GovernanceIssuedCredentialDto(
        String credentialId,
        String token,
        String maskedToken,
        String audience,
        String tenantId,
        String toolId,
        String traceId,
        String executionId,
        String paramsDigest,
        Instant issuedAt,
        Instant expiresAt,
        String status,
        GovernanceSubjectDto subject) {
}
