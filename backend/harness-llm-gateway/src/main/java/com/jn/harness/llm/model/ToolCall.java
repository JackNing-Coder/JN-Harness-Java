package com.jn.harness.llm.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 上游模型返回的工具调用：调用标识、函数名与 JSON 参数。 */
public record ToolCall(String id, String name, Map<String, Object> arguments) {

    public ToolCall {
        id = id == null ? "" : id;
        name = name == null ? "" : name;
        arguments = arguments == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(arguments));
    }
}
