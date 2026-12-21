package com.jn.harness.protocol.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

/** 远端 MCP 工具描述。 */
public record McpRemoteTool(
        String name,
        String title,
        String description,
        Map<String, Object> inputSchema) {

    public McpRemoteTool {
        title = title == null || title.isBlank() ? name : title;
        description = description == null ? "" : description;
        Map<String, Object> copy = new LinkedHashMap<>();
        if (inputSchema != null) {
            inputSchema.forEach((key, value) -> {
                if (key != null && value != null) {
                    copy.put(key, value);
                }
            });
        }
        inputSchema = Map.copyOf(copy);
    }
}
