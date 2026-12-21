package com.jn.harness.observability.audit;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** 执行审计记录，只追加不可修改。 */
public record AuditRecord(
        String id,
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
        Instant timestamp) {

    public AuditRecord {
        detail = detail == null ? Map.of() : Map.copyOf(detail);
        evidenceIds = evidenceIds == null ? List.of() : List.copyOf(evidenceIds);
    }
}
