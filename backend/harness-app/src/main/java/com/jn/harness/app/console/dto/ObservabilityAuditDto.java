package com.jn.harness.app.console.dto;

import com.jn.harness.observability.audit.AuditRecord;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 审计记录视图：执行、租户、用户、Agent、trace、类别、摘要、详情与时间戳。 */
public record ObservabilityAuditDto(
        String auditId,
        String executionId,
        String tenantId,
        String userId,
        String agentId,
        String traceId,
        String category,
        String logicalModel,
        String actualModel,
        String summary,
        Map<String, Object> detail,
        List<String> evidenceIds,
        String approver,
        String approvalDecision,
        String conclusion,
        long timestampMillis) {

    public ObservabilityAuditDto {
        detail = detail == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(detail));
        evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
    }

    public static ObservabilityAuditDto from(AuditRecord record) {
        if (record == null) {
            return null;
        }
        return new ObservabilityAuditDto(
                record.id(),
                record.executionId(),
                record.tenantId(),
                record.userId(),
                record.agentId(),
                record.traceId(),
                record.category(),
                record.logicalModel(),
                record.actualModel(),
                record.summary(),
                record.detail(),
                record.evidenceIds(),
                record.approver(),
                record.approvalDecision(),
                record.conclusion(),
                record.timestamp() == null ? 0L : record.timestamp().toEpochMilli());
    }
}
