package com.jn.harness.app;

import com.jn.harness.agent.middleware.MemoryInjectionMiddleware;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.config.MemoryToolRegistration;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.memory.model.MemoryCleanupReport;
import com.jn.harness.memory.model.MemoryCleanupScope;
import com.jn.harness.memory.model.MemoryQuery;
import com.jn.harness.memory.model.MemoryWriteRequest;
import com.jn.harness.memory.service.ConversationContextService;
import com.jn.harness.memory.service.MemoryCleanupService;
import com.jn.harness.memory.service.MemoryService;
import com.jn.harness.memory.tools.MemoryToolCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 6（6.4-6.6）记忆装配测试：验证 local profile 下记忆工具以正确风险等级与护栏注册到
 * Agent 工具注册表、执行前记忆注入中间件已装配进全局 Middleware 钩子链，
 * 且长对话上下文缓存与一键清理审计服务可直接在应用上下文中工作。
 */
@SpringBootTest
@ActiveProfiles("local")
class MemoryWiringTest {

    @Autowired
    private MemoryToolRegistration memoryToolRegistration;

    @Autowired
    private AgentToolRegistry registry;

    @Autowired
    private MiddlewareChain middlewareChain;

    @Autowired
    private ConversationContextService conversationContextService;

    @Autowired
    private MemoryCleanupService memoryCleanupService;

    @Autowired
    private MemoryService memoryService;

    @Test
    void memoryToolsRegisteredAndInjectionMiddlewareWiredIntoChain() {
        List<String> expectedIds = List.of(MemoryToolCatalog.TOOL_MEMORY_ADD, MemoryToolCatalog.TOOL_MEMORY_SEARCH);
        assertEquals(expectedIds.size(), memoryToolRegistration.registeredToolIds().size());
        assertTrue(memoryToolRegistration.registeredToolIds().containsAll(expectedIds));

        for (String toolId : expectedIds) {
            assertTrue(registry.isRegistered(toolId), "记忆工具应注册到治理注册表: " + toolId);
            assertFalse(registry.isPlanOnly(toolId), "记忆工具均应为可执行工具: " + toolId);
            ToolDefinition definition = registry.currentDefinition(toolId).orElseThrow();
            assertEquals("tenant", definition.resourceScope());
            assertTrue(definition.enabled());
            assertTrue(definition.guardrails().missingRequiredFields().isEmpty(),
                    "九元护栏必填项应完整: " + toolId);
            assertEquals("false", definition.guardrails().asMap().get("requires_ticket"));
        }
        assertEquals(RiskLevel.L0, registry.currentDefinition(MemoryToolCatalog.TOOL_MEMORY_SEARCH)
                .orElseThrow().riskLevel());
        assertEquals(RiskLevel.L1, registry.currentDefinition(MemoryToolCatalog.TOOL_MEMORY_ADD)
                .orElseThrow().riskLevel());

        assertTrue(middlewareChain.middlewares().stream().anyMatch(m -> m instanceof MemoryInjectionMiddleware),
                "Middleware 钩子链应装配执行前记忆注入中间件");
    }

    @Test
    void conversationContextAndCleanupBeansOperateInLocalProfile() {
        String tenant = "wiring-cleanup-tenant";
        conversationContextService.append(tenant, "sess-1", "user", "装配测试对话消息");
        assertFalse(conversationContextService.load(tenant, "sess-1").recentMessages().isEmpty());
        memoryService.saveAtomic(MemoryWriteRequest.builder()
                .tenantId(tenant).domain("sales").type("PREFERENCE").classification("INTERNAL")
                .content("装配测试记忆").confidence(0.9d).source("wiring_test").build());

        MemoryCleanupReport report = memoryCleanupService.cleanupTenant(tenant, "wiring-test");
        assertEquals(MemoryCleanupScope.TENANT, report.scope());
        assertEquals(tenant, report.tenantId());
        assertEquals("wiring-test", report.operator());
        assertEquals(1L, report.l2Count());
        assertEquals(1L, report.cacheCount());
        assertEquals(2L, report.totalCount());
        assertEquals("COMPLETED", report.status());
        assertNotNull(report.auditRecordId());
        assertTrue(memoryService.query(MemoryQuery.builder().tenantId(tenant).includeInactive(true).build())
                .isEmpty());
        assertTrue(conversationContextService.load(tenant, "sess-1").recentMessages().isEmpty());
    }
}
