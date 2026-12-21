package com.jn.harness.app.console.dto;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 控制台预置场景执行结果：返回场景标识、执行状态、可读摘要、关键实体与完整明细。
 * entities 承载关键实体标识与失败错误码，details 承载场景专属步骤与判定明细；
 * 任何场景结果都不包含 apiKey 或一次性凭据明文。
 */
public record ConsoleScenarioDto(
        String scenarioId,
        String status,
        String summary,
        Map<String, Object> entities,
        Map<String, Object> details) {

    public static final String STATUS_COMPLETED = "COMPLETED";

    public ConsoleScenarioDto {
        entities = entities == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(entities));
        details = details == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }
}
