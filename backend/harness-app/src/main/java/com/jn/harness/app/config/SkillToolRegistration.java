package com.jn.harness.app.config;

import java.util.List;

/** 技能工具注册结果：记录已映射并注册到 Agent 工具注册表的技能工具标识列表。 */
public record SkillToolRegistration(List<String> registeredToolIds) {

    public SkillToolRegistration {
        registeredToolIds = registeredToolIds == null ? List.of() : List.copyOf(registeredToolIds);
    }
}
