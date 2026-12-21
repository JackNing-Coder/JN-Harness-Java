package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 结论落库与证据追溯服务：按租户隔离保存结论，并支持凭执行标识查询结论与完整证据标识列表。 */
public class ConclusionService {

    private final Clock clock;
    private final Map<String, List<ConclusionRecord>> byExecution = new LinkedHashMap<>();

    public ConclusionService() {
        this(Clock.systemUTC());
    }

    public ConclusionService(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public synchronized ConclusionRecord persist(String tenantId, String executionId, String agentId,
                                                 String content, List<String> evidenceIds,
                                                 String approvalStatus, String traceId) {
        String normalizedTenant = requireText(tenantId, "tenantId", "结论落库缺少租户标识");
        String normalizedExecution = requireText(executionId, "executionId", "结论落库缺少执行标识");
        String normalizedAgent = requireText(agentId, "agentId", "结论落库缺少 Agent 标识");
        String normalizedContent = requireText(content, "content", "结论落库缺少结论内容");
        if (evidenceIds == null || evidenceIds.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "结论落库缺少证据标识列表",
                    Map.<String, Object>of("field", "evidenceIds"));
        }
        Instant now = clock.instant();
        ConclusionRecord record = new ConclusionRecord(
                "concl-" + UUID.randomUUID(), normalizedExecution, normalizedTenant, normalizedAgent,
                normalizedContent, evidenceIds, approvalStatus, traceId, now);
        byExecution.computeIfAbsent(key(normalizedTenant, normalizedExecution), k -> new ArrayList<>()).add(record);
        return record;
    }

    public synchronized List<ConclusionRecord> findByExecution(String tenantId, String executionId) {
        String normalizedTenant = requireText(tenantId, "tenantId", "结论查询缺少租户标识");
        String normalizedExecution = requireText(executionId, "executionId", "结论查询缺少执行标识");
        List<ConclusionRecord> records = byExecution.get(key(normalizedTenant, normalizedExecution));
        return records == null ? List.of() : List.copyOf(records);
    }

    public synchronized List<ConclusionRecord> listByTenant(String tenantId) {
        String normalizedTenant = requireText(tenantId, "tenantId", "结论查询缺少租户标识");
        String prefix = normalizedTenant + "\u0000";
        List<ConclusionRecord> result = new ArrayList<>();
        byExecution.forEach((key, records) -> {
            if (key.startsWith(prefix)) {
                result.addAll(records);
            }
        });
        return List.copyOf(result);
    }

    /** 凭执行标识追溯完整证据标识列表（按落库结论顺序去重合并）。 */
    public synchronized List<String> evidenceIdsForExecution(String tenantId, String executionId) {
        List<ConclusionRecord> records = findByExecution(tenantId, executionId);
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (ConclusionRecord record : records) {
            ids.addAll(record.evidenceIds());
        }
        return List.copyOf(ids);
    }

    private static String key(String tenantId, String executionId) {
        return tenantId + "\u0000" + executionId;
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
        return value.trim();
    }
}
