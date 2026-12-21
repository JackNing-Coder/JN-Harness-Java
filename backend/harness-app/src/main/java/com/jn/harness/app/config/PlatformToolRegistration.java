package com.jn.harness.app.config;

import java.util.List;

/** 平台工具注册结果：记录已映射并注册到 Agent 工具注册表的平台工具标识列表。 */
public record PlatformToolRegistration(List<String> registeredToolIds) {

    public PlatformToolRegistration {
        registeredToolIds = registeredToolIds == null ? List.of() : List.copyOf(registeredToolIds);
    }
}
