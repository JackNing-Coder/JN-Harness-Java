package com.jn.harness.governance.model;

import java.util.Map;

/** 工具定义：包含风险等级、九元护栏、参数模式与资源范围。 */
public record ToolDefinition(
        String toolId,
        String name,
        String description,
        Map<String, Object> inputSchema,
        RiskLevel riskLevel,
        Guardrails guardrails,
        String resourceScope,
        boolean enabled) {

    public ToolDefinition {
        inputSchema = inputSchema == null ? Map.of() : Map.copyOf(inputSchema);
        guardrails = guardrails == null ? Guardrails.empty() : guardrails;
        resourceScope = resourceScope == null || resourceScope.isBlank() ? "tenant" : resourceScope;
    }

    public ToolDefinition withEnabled(boolean enabled) {
        return new ToolDefinition(toolId, name, description, inputSchema, riskLevel, guardrails, resourceScope, enabled);
    }

    public boolean isSink() {
        return riskLevel != RiskLevel.L0 || guardrails.networkAccess();
    }
}
