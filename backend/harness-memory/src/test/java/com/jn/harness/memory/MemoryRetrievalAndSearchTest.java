package com.jn.harness.memory;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.memory.local.LocalMemoryStore;
import com.jn.harness.memory.model.MemoryClassification;
import com.jn.harness.memory.model.MemoryRecord;
import com.jn.harness.memory.model.MemorySearchHit;
import com.jn.harness.memory.model.MemorySearchRequest;
import com.jn.harness.memory.model.MemoryType;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.MemoryRetrievalService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.memory.tools.MemoryToolCall;
import com.jn.harness.memory.tools.MemoryToolCatalog;
import com.jn.harness.memory.tools.MemoryToolDefinition;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 6（6.4）记忆混合检索与 memory_search 主动召回测试：
 * 覆盖 BM25+KNN 混合检索排序、租户隔离、密级过滤、主动召回工具返回与非法参数拒绝。
 */
class MemoryRetrievalAndSearchTest {

    private static final String TENANT_A = "tenant-a";
    private static final String TENANT_B = "tenant-b";
    private static final Instant NOW = Instant.parse("2026-03-10T10:00:00Z");
    private static final Clock FIXED_CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);

    private LocalMemoryStore store;
    private MemoryService service;
    private MemoryRetrievalService retrieval;
    private MemoryToolCatalog catalog;

    @BeforeEach
    void setUp() {
        store = new LocalMemoryStore();
        service = new MemoryService(store, FIXED_CLOCK);
        retrieval = new MemoryRetrievalService(service);
        catalog = new MemoryToolCatalog(service, retrieval);
    }

    @Test
    void hybridRetrievalRanksRelevantAtomicMemoryFirstAndIsolatesTenantAndLayer() {
        MemoryRecord preferenceA = atomic(TENANT_A, "sales", "PREFERENCE", "INTERNAL",
                "客户偏好季度汇总报告并突出收入增长");
        MemoryRecord budgetA = atomic(TENANT_A, "sales", "BUDGET", "INTERNAL", "项目预算控制在十万元以内");
        MemoryRecord factA = atomic(TENANT_A, "sales", "FACT", "INTERNAL", "系统支持多租户隔离与审计日志");
        MemoryRecord preferenceB = atomic(TENANT_B, "sales", "PREFERENCE", "INTERNAL",
                "客户偏好季度汇总报告并突出收入增长");
        MemoryRecord profileA = service.saveProfile(TENANT_A, null, "sales", "租户画像包含客户偏好季度汇总报告",
                MemoryClassification.INTERNAL, MemoryType.PROFILE, Map.of());
        MemoryRecord noteA = service.appendDailyNote(TENANT_A, "sess-1", "sales",
                "日速记记录客户偏好季度汇总报告", "daily_note", "sess-1", Map.of());
        MemoryRecord checkpointA = service.saveCheckpoint(TENANT_A, "sess-1", "sales",
                "会话Checkpoint记录客户偏好季度汇总报告", Map.of());

        List<MemorySearchHit> hits = retrieval.search(MemorySearchRequest.builder()
                .tenantId(TENANT_A).query("季度汇总报告客户偏好").topK(3).build());

        assertFalse(hits.isEmpty());
        MemorySearchHit top = hits.get(0);
        assertEquals(preferenceA.memoryId(), top.memory().memoryId());
        assertTrue(top.hybridScore() > 0d);
        assertTrue(top.bm25Score() > 0d);
        assertTrue(top.knnScore() > 0d);
        assertTrue(top.bm25Rank() >= 1);
        assertTrue(top.knnRank() >= 1);
        assertTrue(hits.size() <= 3);
        for (MemorySearchHit hit : hits) {
            assertEquals(TENANT_A, hit.memory().tenantId());
            assertEquals(MemoryType.FACT.layer(), hit.memory().layer());
            assertTrue(List.of(preferenceA.memoryId(), budgetA.memoryId(), factA.memoryId())
                    .contains(hit.memory().memoryId()));
            assertFalse(List.of(preferenceB.memoryId(), profileA.memoryId(), noteA.memoryId(),
                    checkpointA.memoryId()).contains(hit.memory().memoryId()));
        }

        // 仅取 1 条与业务域无匹配记忆时不返回
        assertEquals(1, retrieval.search(MemorySearchRequest.builder()
                .tenantId(TENANT_A).query("季度汇总报告客户偏好").topK(1).build()).size());
        assertTrue(retrieval.search(MemorySearchRequest.builder()
                .tenantId(TENANT_A).query("季度汇总报告客户偏好").domain("finance").build()).isEmpty());

        // 按记忆类型过滤召回事实类记忆
        List<MemorySearchHit> factHits = retrieval.search(MemorySearchRequest.builder()
                .tenantId(TENANT_A).query("多租户隔离审计日志").type(MemoryType.FACT).build());
        assertFalse(factHits.isEmpty());
        assertEquals(factA.memoryId(), factHits.get(0).memory().memoryId());
        assertTrue(factHits.stream().allMatch(hit -> hit.memory().type() == MemoryType.FACT));
    }

    @Test
    void memorySearchToolRecallsWithinTenantAndFiltersClassification() {
        MemoryToolDefinition definition = catalog.find(MemoryToolCatalog.TOOL_MEMORY_SEARCH).orElseThrow();
        assertEquals("memory_search", definition.toolId());
        assertEquals("L0", definition.riskLevel().name());
        assertEquals("tenant", definition.resourceScope());
        assertEquals("none", definition.guardrails().get("side_effect"));
        assertEquals("read_only", definition.guardrails().get("reversibility"));
        assertEquals("false", definition.guardrails().get("requires_ticket"));
        assertEquals("true", definition.guardrails().get("idempotent"));
        assertEquals(List.of("query"), definition.inputSchema().get("required"));

        MemoryRecord publicA = atomic(TENANT_A, "sales", "FACT", "PUBLIC", "公开产品定价策略说明");
        MemoryRecord internalA = atomic(TENANT_A, "sales", "PREFERENCE", "INTERNAL", "内部客户偏好季度汇总报告");
        MemoryRecord confidentialA = atomic(TENANT_A, "sales", "BUDGET", "CONFIDENTIAL",
                "机密大客户预算上限与折扣底线");
        MemoryRecord secretA = atomic(TENANT_A, "sales", "FACT", "SECRET", "绝密并购谈判底价方案");
        MemoryRecord internalB = atomic(TENANT_B, "sales", "PREFERENCE", "INTERNAL", "内部客户偏好季度汇总报告");

        MemoryToolCall callA = MemoryToolCall.ofTenant(TENANT_A);
        Map<String, Object> internalResponse = search(callA,
                Map.of("query", "内部客户偏好季度汇总报告"));
        assertEquals(TENANT_A, internalResponse.get("tenantId"));
        assertEquals("INTERNAL", internalResponse.get("classification"));
        List<Map<String, Object>> memories = memories(internalResponse);
        assertFalse(memories.isEmpty());
        assertEquals(internalA.memoryId(), memories.get(0).get("memoryId"));
        assertEquals(memories.size(), internalResponse.get("count"));
        for (Map<String, Object> item : memories) {
            assertEquals(TENANT_A, item.get("tenantId"));
            assertEquals("L2", item.get("layer"));
            assertTrue(List.of("PUBLIC", "INTERNAL").contains(item.get("classification")));
            assertTrue(((Number) item.get("score")).doubleValue() > 0d);
            assertNotNull(item.get("bm25Score"));
            assertNotNull(item.get("knnScore"));
            assertNotNull(item.get("bm25Rank"));
            assertNotNull(item.get("knnRank"));
            assertTrue(List.of(internalA.memoryId(), publicA.memoryId()).contains(item.get("memoryId")));
        }

        // 提高密级上限可召回 CONFIDENTIAL，但 SECRET 仍不可见
        Map<String, Object> confidentialResponse = search(callA,
                Map.of("query", "大客户预算上限折扣底线", "classification", "CONFIDENTIAL"));
        List<Map<String, Object>> confidentialMemories = memories(confidentialResponse);
        assertEquals("CONFIDENTIAL", confidentialResponse.get("classification"));
        assertTrue(confidentialMemories.stream().anyMatch(m -> confidentialA.memoryId().equals(m.get("memoryId"))));
        assertFalse(confidentialMemories.stream().anyMatch(m -> secretA.memoryId().equals(m.get("memoryId"))));
        assertTrue(confidentialMemories.stream().allMatch(m -> !"SECRET".equals(m.get("classification"))));

        // SECRET 密级上限可召回绝密记忆
        Map<String, Object> secretResponse = search(callA,
                Map.of("query", "并购谈判底价方案", "classification", "SECRET"));
        assertTrue(memories(secretResponse).stream().anyMatch(m -> secretA.memoryId().equals(m.get("memoryId"))));

        // 租户 B 召回结果不包含租户 A 的任何记忆
        Map<String, Object> tenantBResponse = search(MemoryToolCall.ofTenant(TENANT_B),
                Map.of("query", "内部客户偏好季度汇总报告", "classification", "SECRET"));
        List<Map<String, Object>> tenantBMemories = memories(tenantBResponse);
        assertFalse(tenantBMemories.isEmpty());
        assertEquals(internalB.memoryId(), tenantBMemories.get(0).get("memoryId"));
        assertTrue(tenantBMemories.stream().allMatch(m -> TENANT_B.equals(m.get("tenantId"))));
        assertTrue(tenantBMemories.stream().noneMatch(m -> List.of(internalA.memoryId(), publicA.memoryId(),
                confidentialA.memoryId(), secretA.memoryId()).contains(m.get("memoryId"))));

        // topK 限制生效
        Map<String, Object> limited = search(callA, Map.of("query", "客户偏好预算折扣底价报告",
                "classification", "SECRET", "topK", 1));
        assertTrue(memories(limited).size() <= 1);
        assertEquals(memories(limited).size(), limited.get("count"));

        // 无候选记录的租户返回空结果
        Map<String, Object> emptyTenant = search(MemoryToolCall.ofTenant("tenant-empty"),
                Map.of("query", "内部客户偏好季度汇总报告"));
        assertEquals(0, emptyTenant.get("count"));
        assertTrue(memories(emptyTenant).isEmpty());
    }

    @Test
    void memorySearchRejectsInvalidArgumentsAndCrossTenantAccess() {
        MemoryToolCall callA = MemoryToolCall.ofTenant(TENANT_A);

        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH, Map.of(), callA), "query");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH,
                Map.of("query", "客户偏好", "tenantId", TENANT_B), callA), "tenantId");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH,
                Map.of("query", "客户偏好", "classification", "TOP_SECRET"), callA), "classification");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH,
                Map.of("query", "客户偏好", "topK", 0), callA), "topK");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH,
                Map.of("query", "客户偏好", "topK", 21), callA), "topK");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH,
                Map.of("query", "客户偏好", "topK", "abc"), callA), "topK");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH,
                Map.of("query", "客户偏好", "type", "UNKNOWN"), callA), "type");
        assertValidation(() -> catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH,
                Map.of("query", "客户偏好", "type", "PROFILE"), callA), "type");
        assertValidation(() -> new MemoryToolCall(null, "u-1", "a-1", null, null, null), "tenantId");
        assertValidation(() -> MemorySearchRequest.builder().query("客户偏好").build(), "tenantId");
        assertValidation(() -> MemorySearchRequest.builder().tenantId(TENANT_A).build(), "query");

        // 未装配检索服务时 memory_search 未注册
        MemoryToolCatalog writeOnly = new MemoryToolCatalog(service);
        assertTrue(writeOnly.find(MemoryToolCatalog.TOOL_MEMORY_SEARCH).isEmpty());
        try {
            writeOnly.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH, Map.of("query", "客户偏好"), callA);
            throw new AssertionError("未注册的 memory_search 应当被拒绝");
        } catch (HarnessException ex) {
            assertEquals(ErrorCode.TOOL_NOT_REGISTERED, ex.errorCode());
        }
        assertEquals(0, store.query(com.jn.harness.memory.model.MemoryQuery.builder().build()).size()
                - store.size() + store.size());
    }

    // ------------------------------------------------------------------ helpers

    private MemoryRecord atomic(String tenant, String domain, String type, String classification, String content) {
        return service.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).domain(domain).type(type).classification(classification)
                .content(content).confidence(0.9d).source("test").build());
    }

    private Map<String, Object> search(MemoryToolCall call, Map<String, Object> arguments) {
        Object result = catalog.execute(MemoryToolCatalog.TOOL_MEMORY_SEARCH, arguments, call);
        assertTrue(result instanceof Map<?, ?>);
        @SuppressWarnings("unchecked")
        Map<String, Object> response = (Map<String, Object>) result;
        return response;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> memories(Map<String, Object> response) {
        Object value = response.get("memories");
        assertTrue(value instanceof List<?>);
        return (List<Map<String, Object>>) value;
    }

    private static void assertValidation(Runnable action, String expectedField) {
        try {
            action.run();
            throw new AssertionError("应当抛出校验异常，字段: " + expectedField);
        } catch (HarnessException ex) {
            assertEquals(ErrorCode.VALIDATION_ERROR, ex.errorCode(), "错误码应为 VALIDATION_ERROR");
            assertTrue(String.valueOf(ex.detail("field").orElse("")).contains(expectedField),
                    "异常字段应为 " + expectedField + "，实际: " + ex.detail("field"));
        }
    }
}
