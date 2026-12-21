package com.jn.harness.app.console.dto;

/** 租户 LLM 配额快照：RPM 与月度 Token 限制、已用量、剩余量与利用率。 */
public record LlmQuotaDto(
        String tenantId,
        long rpmLimit,
        long rpmUsed,
        long rpmRemaining,
        double rpmUtilization,
        long monthlyTokenLimit,
        long usedTokens,
        long monthlyTokensRemaining,
        double tokenUtilization,
        long windowMillis) {
}
