package com.jn.harness.app.console.dto;

import com.jn.harness.app.console.journal.ConsoleDecisionJournal.DecisionRecord;
import com.jn.harness.common.error.ErrorCode;

import java.time.Instant;
import java.util.List;

/** 治理判定日志视图：列表与详情只包含元数据与归一化八环，绝不包含凭据明文。 */
public record GovernanceDecisionDto(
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
        Instant createdAt) {

    public GovernanceDecisionDto {
        ringTrace = ringTrace == null ? List.of() : List.copyOf(ringTrace);
    }

    public static GovernanceDecisionDto from(DecisionRecord record) {
        if (record == null) {
            return null;
        }
        List<GovernanceRingStepDto> rings = record.ringTrace().stream()
                .map(step -> new GovernanceRingStepDto(step.ring(), step.status()))
                .toList();
        return new GovernanceDecisionDto(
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
                resolveCode(record.errorCode()),
                rings,
                record.credentialId(),
                record.approvalTaskId(),
                record.traceId(),
                record.executionId(),
                record.createdAt());
    }

    static Integer resolveCode(String errorCode) {
        if (errorCode == null || errorCode.isBlank()) {
            return null;
        }
        try {
            return ErrorCode.valueOf(errorCode).code();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
