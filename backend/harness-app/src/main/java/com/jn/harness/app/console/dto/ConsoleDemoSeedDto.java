package com.jn.harness.app.console.dto;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 控制台演示数据初始化结果：返回各能力域样例标识与计数快照。
 * 同一租户重复调用返回 alreadySeeded=true 且计数不再翻倍；
 * 响应仅包含掩码 Key，不包含明文 apiKey 或凭据。
 */
public record ConsoleDemoSeedDto(
        String tenantId,
        boolean alreadySeeded,
        List<String> toolIds,
        List<String> agentIds,
        List<String> documentIds,
        MemoryCountsDto memoryCounts,
        String sessionId,
        String commandId,
        String keyId,
        String maskedKey,
        String ragDatasetId,
        String agentDatasetId,
        String mappingId,
        String baselineTaskId,
        String baselineReportId,
        String executionId,
        String traceId,
        Map<String, Integer> counts,
        Instant generatedAt) {

    public ConsoleDemoSeedDto {
        toolIds = toolIds == null ? List.of() : List.copyOf(toolIds);
        agentIds = agentIds == null ? List.of() : List.copyOf(agentIds);
        documentIds = documentIds == null ? List.of() : List.copyOf(documentIds);
        counts = counts == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(counts));
    }

    /** 命中幂等标记时返回副本：标记为已初始化并保留首次初始化时的计数快照。 */
    public ConsoleDemoSeedDto asAlreadySeeded() {
        return new ConsoleDemoSeedDto(tenantId, true, toolIds, agentIds, documentIds, memoryCounts,
                sessionId, commandId, keyId, maskedKey, ragDatasetId, agentDatasetId, mappingId,
                baselineTaskId, baselineReportId, executionId, traceId, counts, generatedAt);
    }
}
