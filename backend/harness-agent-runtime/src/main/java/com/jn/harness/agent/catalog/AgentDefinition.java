package com.jn.harness.agent.catalog;

import java.time.Duration;
import java.util.Set;

/** 垂直 Agent 配置化定义：逻辑模型、系统提示词、技能域、工具集合与默认执行约束。 */
public record AgentDefinition(
        String agentId,
        String displayName,
        String description,
        String domain,
        String logicalModel,
        String systemPrompt,
        Set<String> skillDomains,
        Set<String> tools,
        int maxIterations,
        int tokenBudget,
        Duration timeout) {

    public AgentDefinition {
        if (agentId == null || agentId.isBlank()) {
            throw new IllegalArgumentException("agentId 不能为空");
        }
        displayName = displayName == null || displayName.isBlank() ? agentId : displayName;
        description = description == null ? "" : description;
        domain = domain == null ? "general" : domain;
        if (logicalModel == null || logicalModel.isBlank()) {
            throw new IllegalArgumentException("logicalModel 不能为空: " + agentId);
        }
        systemPrompt = systemPrompt == null ? "" : systemPrompt;
        skillDomains = skillDomains == null ? Set.of() : Set.copyOf(skillDomains);
        tools = tools == null ? Set.of("*") : Set.copyOf(tools);
        maxIterations = maxIterations <= 0 ? 8 : maxIterations;
        tokenBudget = tokenBudget <= 0 ? 4096 : tokenBudget;
        timeout = timeout == null || timeout.isZero() || timeout.isNegative()
                ? Duration.ofSeconds(30) : timeout;
    }

    public static AgentDefinition of(String agentId, String displayName, String description, String domain,
                                     String logicalModel, String systemPrompt,
                                     Set<String> skillDomains, Set<String> tools) {
        return new AgentDefinition(agentId, displayName, description, domain, logicalModel, systemPrompt,
                skillDomains, tools, 8, 4096, Duration.ofSeconds(30));
    }
}
