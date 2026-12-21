package com.jn.harness.app.config;

import java.util.List;

/** 记忆工具注册结果：记录已映射并注册到 Agent 工具注册表的记忆工具标识列表。 */
public record MemoryToolRegistration(List<String> registeredToolIds) {

    public MemoryToolRegistration {
        registeredToolIds = registeredToolIds == null ? List.of() : List.copyOf(registeredToolIds);
    }
}
