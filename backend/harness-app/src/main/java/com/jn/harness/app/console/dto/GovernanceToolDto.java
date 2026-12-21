package com.jn.harness.app.console.dto;

import com.jn.harness.governance.model.ToolDefinition;

import java.util.Map;

/** 治理工具注册表条目：风险等级、九元护栏与是否仅计划输出。 */
public record GovernanceToolDto(
        String toolId,
        String name,
        String description,
        String riskLevel,
        String derivedAction,
        Map<String, Object> inputSchema,
        Map<String, String> guardrails,
        boolean requiresTicket,
        boolean approvalModeRequired,
        boolean networkAccess,
        boolean sink,
        String resourceScope,
        boolean enabled,
        boolean planOnly) {

    public static GovernanceToolDto from(ToolDefinition definition, boolean planOnly) {
        if (definition == null) {
            return null;
        }
        String riskLevel = definition.riskLevel() == null ? null : definition.riskLevel().name();
        String derivedAction = definition.riskLevel() == null ? null : definition.riskLevel().derivedAction().name();
        return new GovernanceToolDto(
                definition.toolId(),
                definition.name(),
                definition.description(),
                riskLevel,
                derivedAction,
                definition.inputSchema(),
                definition.guardrails().asMap(),
                definition.guardrails().requiresTicket(),
                definition.guardrails().approvalModeRequired(),
                definition.guardrails().networkAccess(),
                definition.isSink(),
                definition.resourceScope(),
                definition.enabled(),
                planOnly);
    }
}
