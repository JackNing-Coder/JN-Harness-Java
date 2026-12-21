package com.jn.harness.governance.registry;

import com.jn.harness.governance.model.ToolDefinition;

/** 已注册工具条目：可执行工具持有注册指纹，L3 工具仅计划输出。 */
public record RegisteredTool(ToolDefinition definition, String fingerprint, Availability availability) {

    public enum Availability {
        EXECUTABLE,
        PLAN_ONLY
    }
}
