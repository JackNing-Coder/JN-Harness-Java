package com.jn.harness.app.console.dto;

import com.jn.harness.app.console.journal.ConsoleDecisionJournal.DecisionRecord;

import java.time.Instant;
import java.util.List;

/** 判定模拟响应：判定结论、八环归一化明细、命中环与错误码，ALLOW 时附带一次性凭据明文。 */
public record GovernanceDecideResponse(
        String decisionId,
        String tenantId,
        String toolId,
        String paramsDigest,
        GovernanceSubjectDto subject,
        GovernanceContextDto context,
        String effect,
        String conclusion,
        String derivedAction,
        String riskLevel,
        String reason,
        String hitRing,
        String hitRuleId,
        String denyRuleId,
        String errorCode,
        Integer code,
        List<GovernanceRingStepDto> ringTrace,
        String credentialId,
        String approvalTaskId,
        String traceId,
        String executionId,
        Instant createdAt,
        GovernanceIssuedCredentialDto credential) {

    public GovernanceDecideResponse {
        ringTrace = ringTrace == null ? List.of() : List.copyOf(ringTrace);
    }

    public static GovernanceDecideResponse from(DecisionRecord record, GovernanceIssuedCredentialDto credential) {
        if (record == null) {
            return null;
        }
        List<GovernanceRingStepDto> rings = record.ringTrace().stream()
                .map(step -> new GovernanceRingStepDto(step.ring(), step.status()))
                .toList();
        return new GovernanceDecideResponse(
                record.decisionId(),
                record.tenantId(),
                record.toolId(),
                record.paramsDigest(),
                GovernanceSubjectDto.from(record.subject()),
                GovernanceContextDto.from(record.context()),
                record.effect(),
                record.conclusion(),
                record.derivedAction(),
                record.riskLevel(),
                record.reason(),
                record.hitRing(),
                record.hitRuleId(),
                record.denyRuleId(),
                record.errorCode(),
                GovernanceDecisionDto.resolveCode(record.errorCode()),
                rings,
                record.credentialId(),
                record.approvalTaskId(),
                record.traceId(),
                record.executionId(),
                record.createdAt(),
                credential);
    }
}
