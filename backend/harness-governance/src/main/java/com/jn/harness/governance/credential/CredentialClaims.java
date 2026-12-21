package com.jn.harness.governance.credential;

import java.time.Instant;

/** 凭据核销成功后解析出的声明。 */
public record CredentialClaims(
        String jti,
        String tenantId,
        String userId,
        String agentId,
        String toolId,
        String traceId,
        String executionId,
        String chainId,
        int depth,
        String audience,
        String paramsDigest,
        Instant issuedAt,
        Instant expiresAt) {
}
