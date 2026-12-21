package com.jn.harness.agent.model;

import com.jn.harness.governance.model.RiskLevel;
import com.jn.harness.governance.model.ToolDefinition;

import java.util.Map;

/** 暴露给模型的工具自描述信息：标识、名称、用途、输入参数模式与风险等级。 */
public record ToolDescriptor(
        String toolId,
        String name,
        String description,
        Map<String, Object> inputSchema,
        RiskLevel riskLevel) {

    public ToolDescriptor {
        name = name == null || name.isBlank() ? toolId : name;
        description = description == null ? "" : description;
        inputSchema = inputSchema == null ? Map.of() : Map.copyOf(inputSchema);
    }

    public static ToolDescriptor from(ToolDefinition definition) {
        return new ToolDescriptor(definition.toolId(), definition.name(), definition.description(),
                definition.inputSchema(), definition.riskLevel());
    }
}
