package com.jn.harness.app;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.middleware.AgentMiddleware;
import com.jn.harness.agent.middleware.MemoryInjectionMiddleware;
import com.jn.harness.agent.middleware.MiddlewareChain;
import com.jn.harness.agent.middleware.SkillInjectionMiddleware;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.app.config.SkillToolRegistration;
import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.skill.model.SkillAccessContext;
import com.jn.harness.skill.model.SkillInjectionContext;
import com.jn.harness.skill.model.SkillMarketplaceEntry;
import com.jn.harness.skill.model.SkillMarketplaceQuery;
import com.jn.harness.skill.registry.SkillRegistry;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.service.SkillMarketplaceService;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;
import com.jn.harness.skill.tools.SkillToolCall;
import com.jn.harness.skill.tools.SkillToolCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阶段 7（7.1-7.5）技能子系统装配测试：
 * 验证 local profile 下技能工具以只读风险等级与九元护栏注册到 Agent 工具注册表、
 * 执行前技能注入中间件已装配进全局 Middleware 钩子链，种子技能可注入与检索，
 * 以及动态发布与灰度调整在快照刷新后对注入、工具读取与技能市场生效。
 */
@SpringBootTest
@ActiveProfiles("local")
class SkillWiringTest {

    private static final String TENANT = "wiring-tenant";
    private static final String OTHER_TENANT = "other-tenant";

    @Autowired
    private SkillToolRegistration skillToolRegistration;

    @Autowired
    private AgentToolRegistry registry;

    @Autowired
    private MiddlewareChain middlewareChain;

    @Autowired
    private AgentCatalog agentCatalog;

    @Autowired
    private SkillRegistry skillRegistry;

    @Autowired
    private SkillSnapshotManager skillSnapshotManager;

    @Autowired
    private SkillInjectionService skillInjectionService;

    @Autowired
    private SkillMarketplaceService skillMarketplaceService;

    @Autowired
    private SkillToolCatalog skillToolCatalog;

    @Test
    void skillToolsRegisteredWithReadOnlyGovernanceMetadataAndMiddlewareWired() {
        List<String> expectedIds = List.of(SkillToolCatalog.TOOL_READ_SKILL, SkillToolCatalog.TOOL_SEARCH_SKILL);
        assertEquals(expectedIds.size(), skillToolRegistration.registeredToolIds().size());
        assertTrue(skillToolRegistration.registeredToolIds().containsAll(expectedIds));

        for (String toolId : expectedIds) {
            assertTrue(registry.isRegistered(toolId), "技能工具应注册到治理注册表: " + toolId);
            assertFalse(registry.isPlanOnly(toolId), "技能工具均应为可执行工具: " + toolId);
            ToolDefinition definition = registry.currentDefinition(toolId).orElseThrow();
            assertEquals(RiskLevel.L0, definition.riskLevel());
            assertEquals("tenant", definition.resourceScope());
            assertTrue(definition.enabled());
            assertTrue(definition.guardrails().missingRequiredFields().isEmpty(),
                    "九元护栏必填项应完整: " + toolId);
            assertEquals("none", definition.guardrails().get("side_effect"));
            assertEquals("read_only", definition.guardrails().get("reversibility"));
            assertEquals("false", definition.guardrails().get("requires_ticket"));
        }

        List<AgentMiddleware> chain = middlewareChain.middlewares();
        int memoryIndex = indexOf(chain, MemoryInjectionMiddleware.class);
        int skillIndex = indexOf(chain, SkillInjectionMiddleware.class);
        assertTrue(memoryIndex >= 0, "Middleware 钩子链应装配执行前记忆注入中间件");
        assertTrue(skillIndex > memoryIndex, "技能注入中间件应装配在记忆注入之后");
    }

    @Test
    void seededSkillsInjectedForBuiltInAgentAndListedInMarketplace() {
        Set<String> reportDomains = agentCatalog.get(AgentCatalog.REPORT_GEN).orElseThrow().skillDomains();
        SkillAccessContext context = SkillAccessContext.of(TENANT, AgentCatalog.REPORT_GEN, reportDomains, Set.of());
        SkillInjectionContext injection = skillInjectionService.compose(context);

        assertTrue(injection.hasSkills());
        String fragment = injection.fragment();
        assertTrue(fragment.startsWith(SkillInjectionService.HEADER));
        assertTrue(fragment.contains("- [report-structure-standard@v1] 报告结构规范"), fragment);
        assertTrue(fragment.contains("- [rag-citation-guide@v1] 知识问答引用规范"), fragment);
        assertFalse(fragment.contains("sales-followup-playbook"));
        assertFalse(fragment.contains("case-heal-playbook"));

        List<SkillMarketplaceEntry> entries = skillMarketplaceService.search(
                SkillMarketplaceQuery.of(null, "report-generation", TENANT));
        assertTrue(entries.stream().anyMatch(entry -> "report-structure-standard".equals(entry.skillId())
                && entry.version() == 1 && entry.enabled()
                && SkillMarketplaceEntry.STATUS_FULL.equals(entry.enablementStatus())));
        assertFalse(entries.stream().anyMatch(entry -> "sales-followup-playbook".equals(entry.skillId())));
    }

    @Test
    void dynamicallyPublishedSkillBecomesVisibleAfterRefreshAndRespectsGrayscale() {
        String hotSkill = "wiring-hot-skill";
        skillRegistry.publish(hotSkill, "热发布技能", "验证技能动态刷新装配", "report-generation",
                "热发布技能完整内容");
        skillSnapshotManager.refresh();

        Set<String> reportDomains = agentCatalog.get(AgentCatalog.REPORT_GEN).orElseThrow().skillDomains();
        SkillAccessContext context = SkillAccessContext.of(TENANT, AgentCatalog.REPORT_GEN, reportDomains, Set.of());
        assertTrue(skillInjectionService.compose(context).fragment().contains(hotSkill));

        SkillToolCall call = SkillToolCall.builder()
                .tenantId(TENANT).userId("u-1").agentId(AgentCatalog.REPORT_GEN)
                .allowedDomains(reportDomains).permissions(Set.of()).explicitSkillIds(Set.of())
                .executionId("exec-wiring").traceId("trace-wiring").build();
        @SuppressWarnings("unchecked")
        Map<String, Object> read = (Map<String, Object>) skillToolCatalog.execute(
                SkillToolCatalog.TOOL_READ_SKILL, Map.of("skillId", hotSkill), call);
        assertEquals("热发布技能完整内容", read.get("content"));

        // 灰度至其他租户后，本租户不可见且不可读取，灰度内租户在市场可见
        skillRegistry.enableGrayscale(hotSkill, Set.of(OTHER_TENANT), Set.of());
        skillSnapshotManager.refresh();
        assertFalse(skillInjectionService.compose(context).fragment().contains(hotSkill));
        HarnessException hidden = assertThrows(HarnessException.class, () -> skillToolCatalog.execute(
                SkillToolCatalog.TOOL_READ_SKILL, Map.of("skillId", hotSkill), call));
        assertEquals(ErrorCode.NOT_FOUND, hidden.errorCode());
        assertTrue(skillMarketplaceService.search(SkillMarketplaceQuery.of(null, null, TENANT)).stream()
                .noneMatch(entry -> hotSkill.equals(entry.skillId())));
        assertTrue(skillMarketplaceService.search(SkillMarketplaceQuery.of(null, null, OTHER_TENANT)).stream()
                .anyMatch(entry -> hotSkill.equals(entry.skillId()) && entry.enabled()
                        && SkillMarketplaceEntry.STATUS_GRAYSCALE.equals(entry.enablementStatus())
                        && entry.enabledTenants().contains(OTHER_TENANT)));

        // 恢复全量启用，避免影响共用应用上下文的其他测试
        skillRegistry.enableForAll(hotSkill);
        skillSnapshotManager.refresh();
    }

    private static int indexOf(List<AgentMiddleware> chain, Class<?> type) {
        for (int i = 0; i < chain.size(); i++) {
            if (type.isInstance(chain.get(i))) {
                return i;
            }
        }
        return -1;
    }
}
