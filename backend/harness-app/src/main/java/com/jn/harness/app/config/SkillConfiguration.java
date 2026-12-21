package com.jn.harness.app.config;

import com.jn.harness.agent.catalog.AgentCatalog;
import com.jn.harness.agent.catalog.AgentDefinition;
import com.jn.harness.agent.middleware.SkillInjectionMiddleware;
import com.jn.harness.agent.tools.AgentTool;
import com.jn.harness.agent.tools.AgentToolRegistry;
import com.jn.harness.governance.model.Guardrails;
import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;
import com.jn.harness.skill.registry.SkillRegistry;
import com.jn.harness.skill.service.SkillAccessService;
import com.jn.harness.skill.service.SkillInjectionService;
import com.jn.harness.skill.service.SkillMarketplaceService;
import com.jn.harness.skill.snapshot.ExecutionSkillStateRegistry;
import com.jn.harness.skill.snapshot.SkillSnapshotManager;
import com.jn.harness.skill.tools.SkillToolCall;
import com.jn.harness.skill.tools.SkillToolCatalog;
import com.jn.harness.skill.tools.SkillToolDefinition;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 技能子系统装配配置：
 * 种子技能注册表 → 写时复制技能快照与执行期快照绑定 → 访问拦截/注入/市场服务 →
 * 执行前技能注入中间件与技能工具（read_skill/search_skill 映射为治理工具定义注册到 Agent 工具注册表）。
 */
@Configuration
public class SkillConfiguration {

    @Bean
    public SkillRegistry skillRegistry() {
        SkillRegistry registry = new SkillRegistry();
        // 六类垂直 Agent 对应业务域的种子技能（默认全量启用且无额外权限要求，便于本地演示）
        registry.publish("report-structure-standard", "报告结构规范",
                "定义企业报告章节结构、证据引用与结论撰写规范",
                "report-generation",
                "报告必须包含摘要、分章节分析、证据引用与结论四部分，每项结论需给出证据来源。");
        registry.publish("rag-citation-guide", "知识问答引用规范",
                "说明知识问答中引用来源与证据不足时的回答方式",
                "knowledge-retrieval",
                "回答优先引用检索证据并标注来源；证据不足时明确说明无法确认，禁止编造。");
        registry.publish("sales-followup-playbook", "客户跟进话术手册",
                "提供客户跟进策略、沟通话术与关键偏好记录要点",
                "sales-followup",
                "跟进前回顾客户画像与历史互动，先确认预算与决策链，再给出可执行的跟进计划与话术。");
        registry.publish("defect-root-cause-checklist", "缺陷根因分析清单",
                "提供缺陷归因的证据链梳理与根因验证步骤",
                "defect-analysis",
                "按现象、日志、代码线索、复现条件梳理证据链，给出最可能根因、影响范围与验证建议。");
        registry.publish("case-heal-playbook", "用例自愈修复指南",
                "说明测试用例失败后的定位、修复与沙箱回归流程",
                "test-healing",
                "先分析失败断言与页面或接口变化，定位原因后修复用例，并在沙箱中回归验证。");
        registry.publish("stress-test-plan-template", "压测方案模板",
                "提供压测目标、负载模型、监控指标与风险预案模板",
                "performance-testing",
                "压测方案需明确目标系统、负载目标、压测场景、监控指标与回滚预案。");
        return registry;
    }

    @Bean
    public SkillSnapshotManager skillSnapshotManager(SkillRegistry skillRegistry) {
        return new SkillSnapshotManager(skillRegistry, Clock.systemUTC());
    }

    @Bean
    public ExecutionSkillStateRegistry executionSkillStateRegistry() {
        return new ExecutionSkillStateRegistry();
    }

    @Bean
    public SkillAccessService skillAccessService(SkillSnapshotManager skillSnapshotManager,
                                                 ExecutionSkillStateRegistry executionSkillStateRegistry) {
        return new SkillAccessService(skillSnapshotManager, executionSkillStateRegistry);
    }

    @Bean
    public SkillInjectionService skillInjectionService(SkillAccessService skillAccessService) {
        return new SkillInjectionService(skillAccessService);
    }

    @Bean
    public SkillMarketplaceService skillMarketplaceService(SkillRegistry skillRegistry) {
        return new SkillMarketplaceService(skillRegistry);
    }

    @Bean
    public SkillToolCatalog skillToolCatalog(SkillAccessService skillAccessService) {
        return new SkillToolCatalog(skillAccessService);
    }

    @Bean
    public SkillInjectionMiddleware skillInjectionMiddleware(SkillInjectionService skillInjectionService,
                                                             ExecutionSkillStateRegistry executionSkillStateRegistry,
                                                             SkillSnapshotManager skillSnapshotManager) {
        return new SkillInjectionMiddleware(skillInjectionService, executionSkillStateRegistry, skillSnapshotManager);
    }

    /** 将技能工具目录映射为治理工具定义并注册到 Agent 工具注册表，调用经治理网关执行。 */
    @Bean
    public SkillToolRegistration skillToolRegistration(AgentToolRegistry registry, AgentCatalog agentCatalog,
                                                       SkillToolCatalog catalog) {
        List<String> registered = new ArrayList<>();
        for (SkillToolDefinition skillDefinition : catalog.definitions()) {
            RiskLevel riskLevel = RiskLevel.valueOf(skillDefinition.riskLevel().name());
            ToolDefinition governanceDefinition = new ToolDefinition(
                    skillDefinition.toolId(), skillDefinition.name(), skillDefinition.description(),
                    skillDefinition.inputSchema(), riskLevel, Guardrails.of(skillDefinition.guardrails()),
                    skillDefinition.resourceScope(), true);
            String toolId = skillDefinition.toolId();
            AgentTool handler = (arguments, context) -> {
                Set<String> allowedDomains = agentCatalog.get(context.agentId())
                        .map(AgentDefinition::skillDomains)
                        .orElse(Set.of());
                SkillToolCall call = SkillToolCall.builder()
                        .tenantId(context.tenantId())
                        .userId(context.userId())
                        .agentId(context.agentId())
                        .allowedDomains(allowedDomains)
                        .permissions(Set.of())
                        .explicitSkillIds(Set.of())
                        .executionId(context.executionId())
                        .traceId(context.traceId())
                        .build();
                return catalog.execute(toolId, arguments, call);
            };
            registry.register(governanceDefinition, handler);
            registered.add(toolId);
        }
        return new SkillToolRegistration(registered);
    }
}
