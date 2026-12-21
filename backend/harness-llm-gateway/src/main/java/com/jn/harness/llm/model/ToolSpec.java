package com.jn.harness.llm.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 暴露给上游模型的工具声明（OpenAI function calling 协议）：函数名、用途与 JSON Schema 参数。 */
public record ToolSpec(String name, String description, Map<String, Object> parameters) {

    public ToolSpec {
        name = name == null ? "" : name.trim();
        description = description == null ? "" : description;
        parameters = parameters == null || parameters.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
    }
}
