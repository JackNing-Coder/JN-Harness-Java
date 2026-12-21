package com.jn.harness.app.console.service;

import com.jn.harness.app.console.dto.ConsoleListDto;
import com.jn.harness.app.console.dto.MemoryCleanupReportDto;
import com.jn.harness.app.console.dto.MemoryCleanupReportEntryDto;
import com.jn.harness.app.console.dto.MemoryCleanupRequest;
import com.jn.harness.app.console.dto.MemoryCountsDto;
import com.jn.harness.app.console.dto.MemoryListDto;
import com.jn.harness.app.console.dto.MemoryRecordDto;
import com.jn.harness.app.console.web.ConsoleRequestContext;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.model.MemoryCleanupReport;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.service.MemoryCleanupService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * 记忆控制台服务：封装四层记忆的按条件浏览、各层计数、租户隔离的单条详情与记忆清理。
 * 列表按创建时间倒序返回，计数在未按层级过滤的条件下按 L0-L3 统计；
 * 清理审计记录由领域服务写入，报告列表按当前租户过滤只追加审计中的 MEMORY_CLEANUP 记录。
 */
@Service
public class ConsoleMemoryService {

    private final MemoryService memoryService;
    private final MemoryCleanupService memoryCleanupService;
    private final AuditService auditService;

    public ConsoleMemoryService(MemoryService memoryService, MemoryCleanupService memoryCleanupService,
                                AuditService auditService) {
        this.memoryService = memoryService;
        this.memoryCleanupService = memoryCleanupService;
        this.auditService = auditService;
    }

    // ------------------------------------------------------------------ 记忆浏览

    public MemoryListDto list(ConsoleRequestContext context, String layerRaw, String sessionIdRaw, String typeRaw,
                              boolean includeInactive) {
        String tenantId = context.tenantId();
        MemoryLayer layer = parseLayer(layerRaw);
        MemoryType type = parseType(typeRaw);
        String sessionId = blankToNull(sessionIdRaw);
        List<MemoryRecord> matched = memoryService.query(MemoryQuery.builder()
                .tenantId(tenantId)
                .sessionId(sessionId)
                .type(type)
                .includeInactive(includeInactive)
                .build());
        MemoryCountsDto counts = MemoryCountsDto.from(matched);
        List<MemoryRecordDto> items = new ArrayList<>();
        matched.stream()
                .filter(record -> layer == null || record.layer() == layer)
                .sorted(Comparator
                        .comparing(MemoryRecord::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(MemoryRecord::memoryId, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(MemoryRecordDto::from)
                .forEach(items::add);
        return MemoryListDto.of(items, counts);
    }

    public MemoryRecordDto detail(ConsoleRequestContext context, String memoryId) {
        String id = requireText(memoryId, "memoryId", "记忆标识不能为空");
        MemoryRecord record = memoryService.findById(id)
                .orElseThrow(() -> ConsoleRequestContext.notFound("记忆", id));
        context.requireSameTenant(record.tenantId(), "记忆", id);
        return MemoryRecordDto.from(record);
    }

    // ------------------------------------------------------------------ 记忆清理

    public MemoryCleanupReportDto cleanup(ConsoleRequestContext context, MemoryCleanupRequest request) {
        String sessionId = request == null ? null : blankToNull(request.sessionId());
        MemoryCleanupReport report = sessionId == null
                ? memoryCleanupService.cleanupTenant(context.tenantId(), context.userId())
                : memoryCleanupService.cleanupSession(context.tenantId(), sessionId, context.userId());
        return MemoryCleanupReportDto.from(report);
    }

    public ConsoleListDto<MemoryCleanupReportEntryDto> cleanupReports(ConsoleRequestContext context) {
        List<MemoryCleanupReportEntryDto> items = auditService
                .findByCategory(MemoryCleanupService.AUDIT_CATEGORY_MEMORY_CLEANUP)
                .stream()
                .filter(record -> context.tenantId().equals(record.tenantId()))
                .sorted(Comparator
                        .comparing(AuditRecord::timestamp, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(AuditRecord::id, Comparator.nullsLast(Comparator.naturalOrder())))
                .map(MemoryCleanupReportEntryDto::from)
                .toList();
        return ConsoleListDto.of(items);
    }

    // ------------------------------------------------------------------ 私有辅助

    private static MemoryLayer parseLayer(String raw) {
        String value = blankToNull(raw);
        if (value == null) {
            return null;
        }
        MemoryLayer layer = MemoryLayer.parse(value);
        if (layer == null) {
            throw validation("layer", "非法记忆层级: " + value);
        }
        return layer;
    }

    private static MemoryType parseType(String raw) {
        String value = blankToNull(raw);
        return value == null ? null : MemoryType.parseStrict(value, "type");
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw validation(field, message);
        }
        return value.trim();
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static HarnessException validation(String field, String message) {
        return new HarnessException(ErrorCode.VALIDATION_ERROR, message, Map.<String, Object>of("field", field));
    }
}
