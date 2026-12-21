package com.jn.harness.governance.model;

import java.util.Map;

/** 判定四要素之客体：工具标识、资源 URN 与参数取值。 */
public record ToolObject(String toolId, String resourceUrn, Map<String, Object> params) {

    public ToolObject {
        params = params == null ? Map.of() : Map.copyOf(params);
    }

    public static ToolObject of(String toolId, Map<String, Object> params) {
        return new ToolObject(toolId, null, params);
    }

    public ToolObject withResourceUrn(String resourceUrn) {
        return new ToolObject(toolId, resourceUrn, params);
    }
}
