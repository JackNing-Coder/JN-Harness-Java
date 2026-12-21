package com.jn.harness.app.console.dto;

import com.jn.harness.agent.catalog.AgentDefinition;

import java.util.List;
import java.util.Set;

/** Agent 目录条目：展示垂直 Agent 的逻辑模型、技能域、可用工具与默认执行约束。 */
public record AgentDto(
        String agentId,
        String name,
        String description,
        String domain,
        String logicalModel,
        String systemPrompt,
        List<String> skillDomains,
        List<String> tools,
        int maxIterations,
        int tokenBudget,
        long timeoutMs,
        boolean enabled) {

    public AgentDto {
        skillDomains = skillDomains == null ? List.of() : List.copyOf(skillDomains);
        tools = tools == null ? List.of() : List.copyOf(tools);
    }

    public static AgentDto from(AgentDefinition definition, boolean enabled) {
        if (definition == null) {
            return null;
        }
        return new AgentDto(
                definition.agentId(),
                definition.displayName(),
                definition.description(),
                definition.domain(),
                definition.logicalModel(),
                definition.systemPrompt(),
                sorted(definition.skillDomains()),
                sorted(definition.tools()),
                definition.maxIterations(),
                definition.tokenBudget(),
                definition.timeout() == null ? 0L : definition.timeout().toMillis(),
                enabled);
    }

    private static List<String> sorted(Set<String> values) {
        return values == null ? List.of() : values.stream().sorted().toList();
    }
}
