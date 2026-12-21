package com.jn.harness.app.console.dto;

import com.jn.harness.app.console.journal.ConsoleCredentialJournal.CredentialRecord;

import java.time.Instant;

/**
 * 一次性凭据元数据视图：只包含掩码 token 与元数据，绝不含明文 token 或内部摘要。
 */
public record GovernanceCredentialMetadataDto(
        String credentialId,
        String tenantId,
        String toolId,
        String executionId,
        String traceId,
        GovernanceSubjectDto subject,
        String paramsDigest,
        String maskedToken,
        String audience,
        Instant issuedAt,
        Instant expiresAt,
        String status,
        Instant consumedAt) {

    public static GovernanceCredentialMetadataDto from(CredentialRecord record) {
        if (record == null) {
            return null;
        }
        return new GovernanceCredentialMetadataDto(
                record.credentialId(),
                record.tenantId(),
                record.toolId(),
                record.executionId(),
                record.traceId(),
                GovernanceSubjectDto.from(record.subject()),
                record.paramsDigest(),
                record.maskedToken(),
                record.audience(),
                record.issuedAt(),
                record.expiresAt(),
                record.status(),
                record.consumedAt());
    }
}
