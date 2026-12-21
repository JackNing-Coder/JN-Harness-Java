package com.jn.harness.memory.model;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 审计删除报告：记录清理范围、清理时间、发起人、各层记忆与缓存删除数量、总数与结果状态，
 * 并关联对应的只追加审计记录标识。
 */
public record MemoryCleanupReport(
        String reportId,
        MemoryCleanupScope scope,
        String tenantId,
        String sessionId,
        String operator,
        Instant startedAt,
        Instant completedAt,
        long l0Count,
        long l1Count,
        long l2Count,
        long l3Count,
        long cacheCount,
        long totalCount,
        String status,
        String auditRecordId) {

    public static final String STATUS_COMPLETED = "COMPLETED";

    public MemoryCleanupReport {
        requireText(reportId, "reportId", "清理报告缺少报告标识");
        if (scope == null) {
            throw invalid("scope", "清理报告缺少清理范围");
        }
        requireText(tenantId, "tenantId", "清理报告缺少租户标识");
        requireText(operator, "operator", "清理报告缺少发起人");
        if (startedAt == null) {
            throw invalid("startedAt", "清理报告缺少开始时间");
        }
        if (completedAt == null) {
            throw invalid("completedAt", "清理报告缺少完成时间");
        }
        requireText(status, "status", "清理报告缺少结果状态");
        requireText(auditRecordId, "auditRecordId", "清理报告缺少审计记录标识");
        sessionId = sessionId == null || sessionId.isBlank() ? null : sessionId.trim();
        if (scope == MemoryCleanupScope.SESSION && sessionId == null) {
            throw invalid("sessionId", "按会话清理的报告缺少会话标识");
        }
        if (scope == MemoryCleanupScope.TENANT) {
            sessionId = null;
        }
        l0Count = Math.max(0, l0Count);
        l1Count = Math.max(0, l1Count);
        l2Count = Math.max(0, l2Count);
        l3Count = Math.max(0, l3Count);
        cacheCount = Math.max(0, cacheCount);
        totalCount = l0Count + l1Count + l2Count + l3Count + cacheCount;
    }

    public long memoryCount() {
        return l0Count + l1Count + l2Count + l3Count;
    }

    public Map<MemoryLayer, Long> countByLayer() {
        Map<MemoryLayer, Long> counts = new LinkedHashMap<>();
        counts.put(MemoryLayer.L0, l0Count);
        counts.put(MemoryLayer.L1, l1Count);
        counts.put(MemoryLayer.L2, l2Count);
        counts.put(MemoryLayer.L3, l3Count);
        return counts;
    }

    /** 报告字段的不可变视图（用于日志/审计细节，不含 null 值）。 */
    public Map<String, Object> toMap() {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("reportId", reportId);
        map.put("scope", scope.name());
        map.put("tenantId", tenantId);
        if (sessionId != null) {
            map.put("sessionId", sessionId);
        }
        map.put("operator", operator);
        map.put("startedAt", startedAt.toString());
        map.put("completedAt", completedAt.toString());
        map.put("l0Count", l0Count);
        map.put("l1Count", l1Count);
        map.put("l2Count", l2Count);
        map.put("l3Count", l3Count);
        map.put("memoryCount", memoryCount());
        map.put("cacheCount", cacheCount);
        map.put("totalCount", totalCount);
        map.put("status", status);
        map.put("auditRecordId", auditRecordId);
        return Map.copyOf(map);
    }

    private static void requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw invalid(field, message);
        }
    }

    private static HarnessException invalid(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
