package com.jn.harness.app.console.dto;

import java.time.Instant;

/** 一次性凭据核销结果：声明元数据与核销状态，不含 token 明文。 */
public record GovernanceCredentialConsumedDto(
        String status,
        String credentialId,
        String tenantId,
        String toolId,
        String traceId,
        String executionId,
        String userId,
        String agentId,
        String chainId,
        int depth,
        String audience,
        String paramsDigest,
        Instant issuedAt,
        Instant expiresAt,
        Instant consumedAt) {
}
