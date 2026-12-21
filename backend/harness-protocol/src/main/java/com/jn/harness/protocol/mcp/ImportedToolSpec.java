package com.jn.harness.protocol.mcp;

import com.jn.harness.governance.model.RiskLevel;

import java.util.LinkedHashMap;
import java.util.Map;

/** 导入外部 MCP 工具的规格：必须显式标注本地工具标识、风险等级与九元护栏，注册前强制校验。 */
public record ImportedToolSpec(
        String remoteToolName,
        String toolId,
        String name,
        String description,
        Map<String, Object> inputSchema,
        RiskLevel riskLevel,
        Map<String, String> guardrails,
        String resourceScope) {

    public ImportedToolSpec {
        Map<String, Object> schemaCopy = new LinkedHashMap<>();
        if (inputSchema != null) {
            inputSchema.forEach((key, value) -> {
                if (key != null && value != null) {
                    schemaCopy.put(key, value);
                }
            });
        }
        inputSchema = Map.copyOf(schemaCopy);
        Map<String, String> guardrailCopy = new LinkedHashMap<>();
        if (guardrails != null) {
            guardrails.forEach((key, value) -> {
                if (key != null && value != null) {
                    guardrailCopy.put(key, value);
                }
            });
        }
        guardrails = Map.copyOf(guardrailCopy);
        if (resourceScope == null || resourceScope.isBlank()) {
            resourceScope = "tenant";
        }
    }

    public static ImportedToolSpec of(String remoteToolName, String toolId, String name,
                                      String description, Map<String, Object> inputSchema,
                                      RiskLevel riskLevel, Map<String, String> guardrails) {
        return new ImportedToolSpec(remoteToolName, toolId, name, description, inputSchema,
                riskLevel, guardrails, "tenant");
    }
}
