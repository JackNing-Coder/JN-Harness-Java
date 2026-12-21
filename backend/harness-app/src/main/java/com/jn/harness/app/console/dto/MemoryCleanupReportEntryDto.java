package com.jn.harness.app.console.dto;

import com.jn.harness.observability.audit.AuditRecord;

import java.time.Instant;
import java.util.Map;

/** 清理审计报告条目：由只追加审计记录中的 MEMORY_CLEANUP 明细还原清理报告字段。 */
public record MemoryCleanupReportEntryDto(
        String auditRecordId,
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
        String summary,
        Instant timestamp) {

    public static MemoryCleanupReportEntryDto from(AuditRecord record) {
        if (record == null) {
            return null;
        }
        Map<String, Object> detail = record.detail() == null ? Map.of() : record.detail();
        return new MemoryCleanupReportEntryDto(
                record.id(),
                text(detail.get("reportId")),
                text(detail.get("scope")),
                text(detail.get("tenantId")),
                text(detail.get("sessionId")),
                text(detail.get("operator")),
                instant(detail.get("startedAt")),
                instant(detail.get("completedAt")),
                number(detail.get("l0Count")),
                number(detail.get("l1Count")),
                number(detail.get("l2Count")),
                number(detail.get("l3Count")),
                number(detail.get("memoryCount")),
                number(detail.get("cacheCount")),
                number(detail.get("totalCount")),
                text(detail.get("status")),
                record.summary(),
                record.timestamp());
    }

    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static long number(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static Instant instant(Object value) {
        String text = text(value);
        if (text == null) {
            return null;
        }
        try {
            return Instant.parse(text);
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
