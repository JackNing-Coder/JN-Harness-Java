package com.jn.harness.agent.loop;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 执行轨迹步骤：所属迭次、阶段、摘要、成功标记与诊断明细。 */
public record AgentStep(
        int iteration,
        String phase,
        String summary,
        boolean success,
        Map<String, Object> detail) {

    public AgentStep {
        phase = phase == null ? "" : phase;
        summary = summary == null ? "" : summary;
        Map<String, Object> cleaned = new LinkedHashMap<>();
        if (detail != null) {
            detail.forEach((key, value) -> {
                if (key != null && value != null) {
                    cleaned.put(key, value);
                }
            });
        }
        detail = Collections.unmodifiableMap(cleaned);
    }
}
