package com.jn.harness.app.console.dto;

import com.jn.harness.memory.model.MemoryCleanupReport;

import java.time.Instant;

/** 记忆清理结果报告：清理范围、时间、发起人、各层与缓存删除数量、总数、状态与关联审计记录标识。 */
public record MemoryCleanupReportDto(
        String reportId,
        String scope,
        String tenantId,
        String sessionId,
        String operator,
        Instant startedAt,
        Instant completedAt,
        long l0Count,
        long l1Count,
        long l2Count,
        long l3Count,
        long memoryCount,
        long cacheCount,
        long totalCount,
        String status,
        String auditRecordId) {

    public static MemoryCleanupReportDto from(MemoryCleanupReport report) {
        if (report == null) {
            return null;
        }
        return new MemoryCleanupReportDto(
                report.reportId(),
                report.scope() == null ? null : report.scope().name(),
                report.tenantId(),
                report.sessionId(),
                report.operator(),
                report.startedAt(),
                report.completedAt(),
                report.l0Count(),
                report.l1Count(),
                report.l2Count(),
                report.l3Count(),
                report.memoryCount(),
                report.cacheCount(),
                report.totalCount(),
                report.status(),
                report.auditRecordId());
    }
}
