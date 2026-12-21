package com.jn.harness.protocol.a2a;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** A2A Agent Card：描述 Agent 的能力、技能、工具集合与任务入口。 */
public record AgentCard(
        String agentId,
        String name,
        String description,
        String domain,
        String version,
        String logicalModel,
        Set<String> skills,
        Set<String> tools,
        Map<String, Object> capabilities,
        String endpoint) {

    public AgentCard {
        agentId = agentId == null ? "" : agentId;
        name = name == null || name.isBlank() ? agentId : name;
        description = description == null ? "" : description;
        domain = domain == null ? "general" : domain;
        version = version == null || version.isBlank() ? "1.0.0" : version;
        logicalModel = logicalModel == null ? "" : logicalModel;
        skills = skills == null ? Set.of() : Set.copyOf(skills);
        tools = tools == null ? Set.of() : Set.copyOf(tools);
        Map<String, Object> capabilityCopy = new LinkedHashMap<>();
        if (capabilities != null) {
            capabilities.forEach((key, value) -> {
                if (key != null && value != null) {
                    capabilityCopy.put(key, value);
                }
            });
        }
        capabilities = Map.copyOf(capabilityCopy);
        endpoint = endpoint == null ? "" : endpoint;
    }
}
