package com.jn.harness.memory;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.infra.local.LocalCache;
import com.jn.harness.memory.local.LocalConversationSummarizer;
import com.jn.harness.memory.local.LocalMemoryStore;
import com.jn.harness.memory.model.ConversationPolicy;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryCleanupReport;
import com.jn.harness.memory.model.MemoryCleanupScope;
import com.jn.harness.memory.model.MemoryLayer;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.ConversationContextService;
import com.jn.harness.memory.service.MemoryCleanupService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.observability.audit.AuditRecord;
import com.jn.harness.observability.audit.AuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 6（6.6）一键清理与审计删除报告测试：
 * 覆盖按租户清理各层记忆与缓存的计数准确性、报告字段完整性、按会话清理隔离、
 * 其他租户不受影响与非法参数拒绝。
 */
class MemoryCleanupTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private LocalMemoryStore store;
    private LocalCache cache;
    private MemoryService memoryService;
    private ConversationContextService conversationService;
    private AuditService auditService;
    private MemoryCleanupService cleanupService;

    @BeforeEach
    void setUp() {
        store = new LocalMemoryStore();
        cache = new LocalCache();
        memoryService = new MemoryService(store, FIXED_CLOCK);
        conversationService = new ConversationContextService(cache, new LocalConversationSummarizer(),
                FIXED_CLOCK, ConversationPolicy.of(10, 1000, 2, 200));
        auditService = new AuditService(FIXED_CLOCK);
        cleanupService = new MemoryCleanupService(store, cache, auditService, FIXED_CLOCK);
    }

    @Test
    void cleanupTenantCountsAllLayersAndCachesAndWritesCompleteAuditReport() {
        // 租户 A：L0/L1/L2（含一条 INACTIVE）/L3 各层记忆与两个会话缓存
        memoryService.saveCheckpoint(TENANT_A, "sess-1", "sales", "租户A会话检查点", Map.of());
        memoryService.appendDailyNote(TENANT_A, "sess-1", "sales", "租户A日速记", "daily_note", "sess-1", Map.of());
        MemoryRecord preference = atomic(TENANT_A, null, "PREFERENCE", "客户偏好季度汇总报告");
        MemoryRecord inactiveBudget = atomic(TENANT_A, null, "BUDGET", "已失效预算口径");
        memoryService.markInactive(inactiveBudget.memoryId(), NOW);
        memoryService.saveProfile(TENANT_A, null, "sales", "租户A画像", MemoryClassification.INTERNAL,
                MemoryType.PROFILE, Map.of());
        conversationService.append(TENANT_A, "sess-1", "user", "租户A会话1消息");
        conversationService.append(TENANT_A, "sess-2", "user", "租户A会话2消息");

        // 租户 B：不应受影响
        memoryService.saveCheckpoint(TENANT_B, "sess-1", "sales", "租户B检查点", Map.of());
        atomic(TENANT_B, null, "PREFERENCE", "租户B偏好");
        conversationService.append(TENANT_B, "sess-1", "user", "租户B会话消息");

        MemoryCleanupReport report = cleanupService.cleanupTenant(TENANT_A, "admin-1");

        // 范围、时间、发起人、各类计数与结果状态
        assertTrue(report.reportId().startsWith("cleanup-"));
        assertEquals(MemoryCleanupScope.TENANT, report.scope());
        assertEquals(TENANT_A, report.tenantId());
        assertNull(report.sessionId());
        assertEquals("admin-1", report.operator());
        assertEquals(NOW, report.startedAt());
        assertEquals(NOW, report.completedAt());
        assertFalse(report.completedAt().isBefore(report.startedAt()));
        assertEquals(1L, report.l0Count());
        assertEquals(1L, report.l1Count());
        assertEquals(2L, report.l2Count());
        assertEquals(1L, report.l3Count());
        assertEquals(5L, report.memoryCount());
        assertEquals(2L, report.cacheCount());
        assertEquals(7L, report.totalCount());
        assertEquals("COMPLETED", report.status());
        assertNotNull(report.auditRecordId());
        assertEquals(Map.of(MemoryLayer.L0, 1L, MemoryLayer.L1, 1L, MemoryLayer.L2, 2L, MemoryLayer.L3, 1L),
                report.countByLayer());

        Map<String, Object> map = report.toMap();
        assertEquals(report.reportId(), map.get("reportId"));
        assertEquals("TENANT", map.get("scope"));
        assertEquals(TENANT_A, map.get("tenantId"));
        assertFalse(map.containsKey("sessionId"));
        assertEquals("admin-1", map.get("operator"));
        assertEquals(NOW.toString(), map.get("startedAt"));
        assertEquals(NOW.toString(), map.get("completedAt"));
        assertEquals(1L, map.get("l0Count"));
        assertEquals(1L, map.get("l1Count"));
        assertEquals(2L, map.get("l2Count"));
        assertEquals(1L, map.get("l3Count"));
        assertEquals(5L, map.get("memoryCount"));
        assertEquals(2L, map.get("cacheCount"));
        assertEquals(7L, map.get("totalCount"));
        assertEquals("COMPLETED", map.get("status"));
        assertEquals(report.auditRecordId(), map.get("auditRecordId"));

        // 租户 A 记忆与缓存全部删除，租户 B 完整保留
        assertTrue(store.query(MemoryQuery.builder().tenantId(TENANT_A).includeInactive(true).build()).isEmpty());
        assertEquals(2, store.size());
        assertEquals(1, store.query(MemoryQuery.builder().tenantId(TENANT_B).layer(MemoryLayer.L0).build()).size());
        assertEquals(1, store.query(MemoryQuery.builder().tenantId(TENANT_B).layer(MemoryLayer.L2).build()).size());
        assertTrue(conversationService.load(TENANT_A, "sess-1").recentMessages().isEmpty());
        assertTrue(conversationService.load(TENANT_A, "sess-2").recentMessages().isEmpty());
        assertFalse(conversationService.load(TENANT_B, "sess-1").recentMessages().isEmpty());
        assertTrue(cache.get(ConversationContextService.cacheKey(TENANT_A, "sess-1")).isEmpty());
        assertTrue(cache.get(ConversationContextService.cacheKey(TENANT_A, "sess-2")).isEmpty());
        assertTrue(cache.get(ConversationContextService.cacheKey(TENANT_B, "sess-1")).isPresent());

        // 审计服务写入 MEMORY_CLEANUP 记录并携带报告全部字段
        List<AuditRecord> audits = auditService.findByCategory(MemoryCleanupService.AUDIT_CATEGORY_MEMORY_CLEANUP);
        assertEquals(1, audits.size());
        AuditRecord audit = audits.get(0);
        assertEquals(report.auditRecordId(), audit.id());
        assertEquals(TENANT_A, audit.tenantId());
        assertEquals("admin-1", audit.userId());
        assertEquals("MEMORY_CLEANUP", audit.category());
        assertEquals(NOW, audit.timestamp());
        assertTrue(audit.summary().contains("记忆清理完成"));
        assertTrue(audit.summary().contains("TENANT"));
        assertTrue(audit.summary().contains("admin-1"));
        assertEquals(report.reportId(), audit.detail().get("reportId"));
        assertEquals("TENANT", audit.detail().get("scope"));
        assertEquals(TENANT_A, audit.detail().get("tenantId"));
        assertFalse(audit.detail().containsKey("sessionId"));
        assertEquals("admin-1", audit.detail().get("operator"));
        assertEquals(NOW.toString(), audit.detail().get("startedAt"));
        assertEquals(NOW.toString(), audit.detail().get("completedAt"));
        assertEquals(1L, audit.detail().get("l0Count"));
        assertEquals(1L, audit.detail().get("l1Count"));
        assertEquals(2L, audit.detail().get("l2Count"));
        assertEquals(1L, audit.detail().get("l3Count"));
        assertEquals(2L, audit.detail().get("cacheCount"));
        assertEquals(7L, audit.detail().get("totalCount"));
        assertEquals("COMPLETED", audit.detail().get("status"));
        assertNotNull(preference.memoryId());
        assertEquals(0, store.query(MemoryQuery.builder().tenantId(TENANT_A).includeInactive(true).build()).size());
    }

    @Test
    void cleanupSessionDeletesOnlyTargetSessionMemoryAndCache() {
        // 租户 A：会话 sess-1 的 L0/L1/L2、会话 sess-2 的 L2 与租户级 L3 画像
        memoryService.saveCheckpoint(TENANT_A, "sess-1", "sales", "会话1检查点", Map.of());
        memoryService.appendDailyNote(TENANT_A, "sess-1", "sales", "会话1日速记", "daily_note", "sess-1", Map.of());
        atomic(TENANT_A, "sess-1", "PREFERENCE", "会话1偏好记忆");
        atomic(TENANT_A, "sess-2", "PREFERENCE", "会话2偏好记忆");
        memoryService.saveProfile(TENANT_A, null, "sales", "租户A画像", MemoryClassification.INTERNAL,
                MemoryType.PROFILE, Map.of());
        conversationService.append(TENANT_A, "sess-1", "user", "租户A会话1消息");
        conversationService.append(TENANT_A, "sess-2", "user", "租户A会话2消息");
        memoryService.saveCheckpoint(TENANT_B, "sess-1", "sales", "租户B检查点", Map.of());
        conversationService.append(TENANT_B, "sess-1", "user", "租户B会话消息");

        MemoryCleanupReport report = cleanupService.cleanupSession(TENANT_A, "sess-1", "user-9");

        assertEquals(MemoryCleanupScope.SESSION, report.scope());
        assertEquals(TENANT_A, report.tenantId());
        assertEquals("sess-1", report.sessionId());
        assertEquals("user-9", report.operator());
        assertEquals(NOW, report.startedAt());
        assertEquals(NOW, report.completedAt());
        assertEquals(1L, report.l0Count());
        assertEquals(1L, report.l1Count());
        assertEquals(1L, report.l2Count());
        assertEquals(0L, report.l3Count());
        assertEquals(3L, report.memoryCount());
        assertEquals(1L, report.cacheCount());
        assertEquals(4L, report.totalCount());
        assertEquals("COMPLETED", report.status());
        assertNotNull(report.auditRecordId());
        assertEquals("sess-1", report.toMap().get("sessionId"));

        // 仅 sess-1 关联记忆与缓存被清理，同租户 sess-2 与租户级画像及其他租户不受影响
        assertTrue(store.query(MemoryQuery.builder().tenantId(TENANT_A).sessionId("sess-1")
                .includeInactive(true).build()).isEmpty());
        List<MemoryRecord> remainingA = store.query(MemoryQuery.builder().tenantId(TENANT_A)
                .includeInactive(true).build());
        assertEquals(2, remainingA.size());
        assertTrue(remainingA.stream().anyMatch(r -> r.layer() == MemoryLayer.L3));
        assertTrue(remainingA.stream().anyMatch(r -> r.layer() == MemoryLayer.L2
                && "sess-2".equals(r.sessionId())));
        assertTrue(store.query(MemoryQuery.builder().tenantId(TENANT_B).includeInactive(true).build()).size() == 1);
        assertTrue(conversationService.load(TENANT_A, "sess-1").recentMessages().isEmpty());
        assertFalse(conversationService.load(TENANT_A, "sess-2").recentMessages().isEmpty());
        assertFalse(conversationService.load(TENANT_B, "sess-1").recentMessages().isEmpty());

        List<AuditRecord> audits = auditService.findByCategory(MemoryCleanupService.AUDIT_CATEGORY_MEMORY_CLEANUP);
        assertEquals(1, audits.size());
        AuditRecord audit = audits.get(0);
        assertEquals(report.auditRecordId(), audit.id());
        assertEquals(TENANT_A, audit.tenantId());
        assertEquals("user-9", audit.userId());
        assertEquals("SESSION", audit.detail().get("scope"));
        assertEquals("sess-1", audit.detail().get("sessionId"));
        assertEquals(1L, audit.detail().get("l2Count"));
        assertEquals(0L, audit.detail().get("l3Count"));
        assertEquals(1L, audit.detail().get("cacheCount"));
        assertEquals(4L, audit.detail().get("totalCount"));
        assertEquals("COMPLETED", audit.detail().get("status"));
    }

    @Test
    void defaultOperatorEmptyTenantAndInvalidArgumentsAreHandled() {
        MemoryCleanupReport report = cleanupService.cleanupTenant(TENANT_B);
        assertEquals(MemoryCleanupService.DEFAULT_OPERATOR, report.operator());
        assertEquals("system", report.operator());
        assertEquals(0L, report.l0Count());
        assertEquals(0L, report.l1Count());
        assertEquals(0L, report.l2Count());
        assertEquals(0L, report.l3Count());
        assertEquals(0L, report.memoryCount());
        assertEquals(0L, report.cacheCount());
        assertEquals(0L, report.totalCount());
        assertEquals("COMPLETED", report.status());
        assertNotNull(report.auditRecordId());

        assertValidation(() -> cleanupService.cleanupTenant(" ", "op"), "tenantId");
        assertValidation(() -> cleanupService.cleanupTenant(TENANT_A, " "), "operator");
        assertValidation(() -> cleanupService.cleanupSession(TENANT_A, null, "op"), "sessionId");
        assertValidation(() -> cleanupService.cleanupSession(" ", "sess-1", "op"), "tenantId");
        assertValidation(() -> cleanupService.cleanupSession(TENANT_A, "sess-1", " "), "operator");
        assertValidation(() -> new MemoryCleanupService(null, cache, auditService), null);
        assertValidation(() -> new MemoryCleanupService(store, null, auditService), null);
        assertValidation(() -> new MemoryCleanupService(store, cache, null), null);

        // 报告字段完整性校验：缺失发起人/状态/审计标识被拒，总数按各类计数自动汇总
        assertValidation(() -> new MemoryCleanupReport("report-1", MemoryCleanupScope.TENANT, TENANT_A, null,
                " ", NOW, NOW, 1, 0, 0, 0, 2, 0, "COMPLETED", "audit-1"), "operator");
        assertValidation(() -> new MemoryCleanupReport("report-1", MemoryCleanupScope.SESSION, TENANT_A, null,
                "op", NOW, NOW, 0, 0, 0, 0, 0, 0, "COMPLETED", "audit-1"), "sessionId");
        assertValidation(() -> new MemoryCleanupReport("report-1", MemoryCleanupScope.TENANT, TENANT_A, null,
                "op", NOW, NOW, 0, 0, 0, 0, 0, 0, " ", "audit-1"), "status");
        MemoryCleanupReport normalized = new MemoryCleanupReport("report-1", MemoryCleanupScope.TENANT, TENANT_A,
                "ignored-session", "op", NOW, NOW, 1, 0, 0, 0, 2, 999, "COMPLETED", "audit-1");
        assertNull(normalized.sessionId());
        assertEquals(3L, normalized.totalCount());
        assertEquals(1L, normalized.memoryCount());
    }

    private MemoryRecord atomic(String tenant, String sessionId, String type, String content) {
        return memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).sessionId(sessionId).domain("sales").type(type)
                .classification("INTERNAL").content(content).confidence(0.9d).source("test").build());
    }

    private static void assertValidation(Runnable action, String expectedField) {
        try {
            action.run();
            throw new AssertionError("应当抛出校验异常" + (expectedField == null ? "" : "，字段: " + expectedField));
        } catch (HarnessException ex) {
            assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode());
            if (expectedField != null) {
                assertTrue(String.valueOf(ex.detail("field").orElse("")).contains(expectedField),
                        "异常字段应为 " + expectedField + "，实际: " + ex.detail("field"));
            }
        }
    }
}
