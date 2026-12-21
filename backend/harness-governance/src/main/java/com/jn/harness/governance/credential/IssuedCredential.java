package com.jn.harness.governance.credential;

import java.time.Instant;

/** 签发的一次性执行凭据。 */
public record IssuedCredential(
        String token,
        String jti,
        String audience,
        String toolId,
        String traceId,
        String paramsDigest,
        Instant issuedAt,
        Instant expiresAt) {
}
