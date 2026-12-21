package com.jn.harness.app.console.dto;

import com.fasterxml.jackson.annotation.JsonProperty;

/** 对话用量：采用 OpenAI 兼容的提示/补全/总 token 字段名。 */
public record LlmChatUsageDto(
        @JsonProperty("prompt_tokens") long promptTokens,
        @JsonProperty("completion_tokens") long completionTokens,
        @JsonProperty("total_tokens") long totalTokens) {
}
