package com.jn.harness.knowledge.tools;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 平台工具定义：声明工具标识、风险等级、参数模式、所需资源范围与九元护栏，
 * 由应用装配层映射为治理工具定义并注册到 Agent 工具注册表。
 */
public record PlatformToolDefinition(
        String toolId,
        String name,
        String description,
        Map<String, Object> inputSchema,
        PlatformRiskLevel riskLevel,
        String resourceScope,
        Map<String, String> guardrails,
        PlatformToolHandler handler) {

    /** 九元护栏中的必填五项。 */
    public static final List<String> REQUIRED_GUARDRAILS = List.of(
            "side_effect", "reversibility", "blast_radius", "data_class", "requires_ticket");

    public PlatformToolDefinition {
        if (toolId == null || toolId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具缺少标识",
                    Map.<String, Object>of("field", "toolId"));
        }
        toolId = toolId.trim();
        if (name == null || name.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具缺少名称: " + toolId,
                    Map.<String, Object>of("field", "name", "toolId", toolId));
        }
        if (description == null || description.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具缺少描述: " + toolId,
                    Map.<String, Object>of("field", "description", "toolId", toolId));
        }
        if (riskLevel == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具缺少风险等级: " + toolId,
                    Map.<String, Object>of("field", "riskLevel", "toolId", toolId));
        }
        if (handler == null) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具缺少处理实现: " + toolId,
                    Map.<String, Object>of("field", "handler", "toolId", toolId));
        }
        inputSchema = validateSchema(toolId, inputSchema);
        guardrails = validateGuardrails(toolId, guardrails);
        resourceScope = resourceScope == null || resourceScope.isBlank() ? "tenant" : resourceScope.trim();
    }

    private static Map<String, Object> validateSchema(String toolId, Map<String, Object> schema) {
        if (schema == null || schema.isEmpty()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "平台工具缺少参数模式: " + toolId,
                    Map.<String, Object>of("field", "inputSchema", "toolId", toolId));
        }
        if (!"object".equals(schema.get("type"))) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具参数模式根类型必须为 object: " + toolId,
                    Map.<String, Object>of("field", "inputSchema.type", "toolId", toolId));
        }
        if (!(schema.get("properties") instanceof Map<?, ?> properties)) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具参数模式缺少 properties: " + toolId,
                    Map.<String, Object>of("field", "inputSchema.properties", "toolId", toolId));
        }
        Object requiredObj = schema.get("required");
        if (requiredObj != null) {
            if (!(requiredObj instanceof List<?> required)) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR, "工具参数模式 required 必须为数组: " + toolId,
                        Map.<String, Object>of("field", "inputSchema.required", "toolId", toolId));
            }
            for (Object item : required) {
                String parameter = String.valueOf(item);
                if (!properties.containsKey(parameter)) {
                    throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                            "工具必填参数未在 properties 中声明: " + parameter,
                            Map.<String, Object>of("field", "inputSchema.required",
                                    "toolId", toolId, "parameter", parameter));
                }
            }
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        schema.forEach((key, value) -> {
            if (key != null && value != null) {
                copy.put(key, value);
            }
        });
        return Collections.unmodifiableMap(copy);
    }

    private static Map<String, String> validateGuardrails(String toolId, Map<String, String> raw) {
        Map<String, String> copy = new LinkedHashMap<>();
        if (raw != null) {
            raw.forEach((key, value) -> {
                if (key != null && value != null && !key.isBlank() && !value.isBlank()) {
                    copy.put(key.trim(), value.trim());
                }
            });
        }
        for (String field : REQUIRED_GUARDRAILS) {
            if (!copy.containsKey(field)) {
                throw new HarnessException(ErrorCode.VALIDATION_ERROR,
                        "平台工具缺少护栏字段: " + field,
                        Map.<String, Object>of("field", "guardrails." + field, "toolId", toolId));
            }
        }
        return Collections.unmodifiableMap(copy);
    }
}
