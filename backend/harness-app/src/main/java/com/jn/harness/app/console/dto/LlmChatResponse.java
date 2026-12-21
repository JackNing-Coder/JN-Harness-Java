package com.jn.harness.app.console.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.jn.harness.llm.metering.MeteringSummary;
import com.jn.harness.llm.model.LlmResponse;

import java.util.Map;
import java.util.UUID;

/**
 * 控制台 LLM 对话响应：包含生成内容、OpenAI 风格用量、网关执行元数据（x_harness）
 * 与调用后的租户计量汇总（metering）。
 */
public record LlmChatResponse(
        String id,
        String object,
        String model,
        String content,
        String finishReason,
        LlmChatUsageDto usage,
        @JsonProperty("x_harness") LlmChatHarnessDto harness,
        LlmMeteringSummaryDto metering) {

    public static LlmChatResponse from(LlmResponse response, MeteringSummary metering) {
        if (response == null) {
            return null;
        }
        Map<String, Object> metadata = response.metadata() == null ? Map.of() : response.metadata();
        LlmChatHarnessDto harness = new LlmChatHarnessDto(
                response.logicalModel(),
                response.scene(),
                response.actualModel(),
                response.backendId(),
                asString(metadata.get("provider")),
                asBoolean(metadata.get("sceneMatched")),
                response.degraded(),
                response.cacheHit(),
                asInt(metadata.get("attempts")),
                asDouble(metadata.get("cost")),
                asLong(metadata.get("savedTokens")),
                asString(metadata.get("traceId")));
        LlmChatUsageDto usage = new LlmChatUsageDto(
                response.inputTokens(),
                response.outputTokens(),
                response.totalTokens());
        return new LlmChatResponse(
                "chatcmpl-" + UUID.randomUUID().toString().replace("-", ""),
                "chat.completion",
                response.logicalModel(),
                response.content(),
                response.finishReason(),
                usage,
                harness,
                LlmMeteringSummaryDto.from(metering));
    }

    private static String asString(Object value) {
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        return null;
    }

    private static boolean asBoolean(Object value) {
        return value instanceof Boolean flag && flag;
    }

    private static int asInt(Object value) {
        return value instanceof Number number ? number.intValue() : 0;
    }

    private static double asDouble(Object value) {
        return value instanceof Number number ? number.doubleValue() : 0.0d;
    }

    private static Long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }
}
