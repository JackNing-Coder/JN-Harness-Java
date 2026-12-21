package com.jn.harness.memory.service;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.infra.port.CachePort;
import com.jn.harness.memory.model.MemoryCleanupReport;
import com.jn.harness.memory.model.MemoryCleanupScope;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.port.MemoryStorePort;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;

import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 记忆一键清理服务：按租户或按会话删除 L0-L3 全部记忆（含已失效记录）与长对话缓存，
 * 统计各类删除数量并输出审计删除报告，同时向只追加审计服务写入 MEMORY_CLEANUP 记录。
 * 清理严格限定在目标租户/会话范围内，不影响其他租户。
 */
public class MemoryCleanupService {

    public static final String AUDIT_CATEGORY_MEMORY_CLEANUP = "MEMORY_CLEANUP";
    public static final String DEFAULT_OPERATOR = "system";

    private final MemoryStorePort store;
    private final CachePort cache;
    private final AuditService auditService;
    private final Clock clock;

    public MemoryCleanupService(MemoryStorePort store, CachePort cache, AuditService auditService) {
        this(store, cache, auditService, Clock.systemUTC());
    }

    public MemoryCleanupService(MemoryStorePort store, CachePort cache, AuditService auditService, Clock clock) {
        if (store == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆清理缺少记忆存储端口");
        }
        if (cache == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆清理缺少缓存端口");
        }
        if (auditService == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "记忆清理缺少审计服务");
        }
        this.store = store;
        this.cache = cache;
        this.auditService = auditService;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    public MemoryStorePort store() {
        return store;
    }

    public CachePort cache() {
        return cache;
    }

    public AuditService auditService() {
        return auditService;
    }

    public Clock clock() {
        return clock;
    }

    /** 按租户清理全部记忆与缓存（默认发起人 system）。 */
    public MemoryCleanupReport cleanupTenant(String tenantId) {
        return cleanupTenant(tenantId, DEFAULT_OPERATOR);
    }

    /** 按租户清理全部记忆与缓存，返回包含范围、时间、发起人、各类计数与状态的审计删除报告。 */
    public MemoryCleanupReport cleanupTenant(String tenantId, String operator) {
        String tenant = requireText(tenantId, "tenantId", "按租户清理记忆缺少租户标识");
        String actor = requireText(operator, "operator", "按租户清理记忆缺少发起人");
        Instant startedAt = clock.instant();
        List<MemoryRecord> records = store.query(MemoryQuery.builder()
                .tenantId(tenant).includeInactive(true).build());
        LayerCounts counts = deleteRecords(records);
        long cacheCount = cache.evictByPrefix(ConversationContextService.tenantCachePrefix(tenant));
        Instant completedAt = clock.instant();
        return finish(MemoryCleanupScope.TENANT, tenant, null, actor, startedAt, completedAt, counts, cacheCount);
    }

    /** 按会话清理该会话关联的记忆与缓存（默认发起人 system）。 */
    public MemoryCleanupReport cleanupSession(String tenantId, String sessionId) {
        return cleanupSession(tenantId, sessionId, DEFAULT_OPERATOR);
    }

    /** 按会话清理该会话关联的记忆与缓存，不影响同租户其他会话与其他租户。 */
    public MemoryCleanupReport cleanupSession(String tenantId, String sessionId, String operator) {
        String tenant = requireText(tenantId, "tenantId", "按会话清理记忆缺少租户标识");
        String session = requireText(sessionId, "sessionId", "按会话清理记忆缺少会话标识");
        String actor = requireText(operator, "operator", "按会话清理记忆缺少发起人");
        Instant startedAt = clock.instant();
        List<MemoryRecord> records = store.query(MemoryQuery.builder()
                .tenantId(tenant).sessionId(session).includeInactive(true).build());
        LayerCounts counts = deleteRecords(records);
        long cacheCount = cache.evict(ConversationContextService.cacheKey(tenant, session)) ? 1L : 0L;
        Instant completedAt = clock.instant();
        return finish(MemoryCleanupScope.SESSION, tenant, session, actor, startedAt, completedAt, counts, cacheCount);
    }

    // ------------------------------------------------------------------ internal

    private LayerCounts deleteRecords(List<MemoryRecord> records) {
        LayerCounts counts = new LayerCounts();
        for (MemoryRecord record : records) {
            if (store.delete(record.memoryId())) {
                counts.increment(record.layer());
            }
        }
        return counts;
    }

    private MemoryCleanupReport finish(MemoryCleanupScope scope, String tenantId, String sessionId,
                                       String operator, Instant startedAt, Instant completedAt,
                                       LayerCounts counts, long cacheCount) {
        String reportId = "cleanup-" + UUID.randomUUID();
        long memoryCount = counts.total();
        long totalCount = memoryCount + cacheCount;
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("reportId", reportId);
        detail.put("scope", scope.name());
        detail.put("tenantId", tenantId);
        if (sessionId != null) {
            detail.put("sessionId", sessionId);
        }
        detail.put("operator", operator);
        detail.put("startedAt", startedAt.toString());
        detail.put("completedAt", completedAt.toString());
        detail.put("l0Count", counts.l0);
        detail.put("l1Count", counts.l1);
        detail.put("l2Count", counts.l2);
        detail.put("l3Count", counts.l3);
        detail.put("memoryCount", memoryCount);
        detail.put("cacheCount", cacheCount);
        detail.put("totalCount", totalCount);
        detail.put("status", MemoryCleanupReport.STATUS_COMPLETED);
        String summary = "记忆清理完成：范围=" + scope.name() + "，租户=" + tenantId
                + (sessionId == null ? "" : "，会话=" + sessionId)
                + "，发起人=" + operator
                + "，记忆=" + memoryCount + "（L0=" + counts.l0 + ", L1=" + counts.l1
                + ", L2=" + counts.l2 + ", L3=" + counts.l3 + "），缓存=" + cacheCount
                + "，状态=" + MemoryCleanupReport.STATUS_COMPLETED;
        AuditRecord audit = auditService.appendSimple(null, tenantId, operator, null,
                AUDIT_CATEGORY_MEMORY_CLEANUP, summary, Map.copyOf(detail));
        return new MemoryCleanupReport(reportId, scope, tenantId, sessionId, operator, startedAt, completedAt,
                counts.l0, counts.l1, counts.l2, counts.l3, cacheCount, totalCount,
                MemoryCleanupReport.STATUS_COMPLETED, audit.id());
    }

    private static String requireText(String value, String field, String message) {
        if (value == null || value.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, message,
                    Map.<String, Object>of("field", field));
        }
        return value.trim();
    }

    private static final class LayerCounts {
        private long l0;
        private long l1;
        private long l2;
        private long l3;

        private void increment(MemoryLayer layer) {
            switch (layer) {
                case L0 -> l0++;
                case L1 -> l1++;
                case L2 -> l2++;
                case L3 -> l3++;
            }
        }

        private long total() {
            return l0 + l1 + l2 + l3;
        }
    }
}
