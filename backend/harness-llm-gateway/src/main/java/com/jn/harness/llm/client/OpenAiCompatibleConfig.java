package com.jn.harness.llm.client;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;
import com.jn.harness.llm.routing.ModelProvider;

import java.time.Duration;

/** OpenAI 兼容协议客户端配置：提供方预设（DeepSeek / Qwen / 自托 SGLang+Triton）与超时。 */
public record OpenAiCompatibleConfig(
        ModelProvider provider,
        String baseUrl,
        String apiKey,
        String actualModel,
        Duration timeout) {

    public OpenAiCompatibleConfig {
        provider = provider == null ? ModelProvider.DEEPSEEK : provider;
        String rawBaseUrl = baseUrl == null || baseUrl.isBlank() ? provider.defaultBaseUrl() : baseUrl.trim();
        while (rawBaseUrl.endsWith("/")) {
            rawBaseUrl = rawBaseUrl.substring(0, rawBaseUrl.length() - 1);
        }
        baseUrl = rawBaseUrl;
        apiKey = apiKey == null ? "" : apiKey;
        if (actualModel == null || actualModel.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "实际模型名不能为空");
        }
        actualModel = actualModel.trim();
        timeout = timeout == null || timeout.isZero() || timeout.isNegative() ? Duration.ofSeconds(30) : timeout;
    }

    public String chatCompletionsUrl() {
        return baseUrl + "/chat/completions";
    }

    public static OpenAiCompatibleConfig deepseek(String apiKey, String actualModel) {
        return new OpenAiCompatibleConfig(ModelProvider.DEEPSEEK, ModelProvider.DEEPSEEK.defaultBaseUrl(), apiKey,
                actualModel, Duration.ofSeconds(30));
    }

    public static OpenAiCompatibleConfig qwen(String apiKey, String actualModel) {
        return new OpenAiCompatibleConfig(ModelProvider.QWEN, ModelProvider.QWEN.defaultBaseUrl(), apiKey,
                actualModel, Duration.ofSeconds(30));
    }

    public static OpenAiCompatibleConfig sglangTriton(String baseUrl, String actualModel) {
        return new OpenAiCompatibleConfig(ModelProvider.SGLANG_TRITON, baseUrl, "", actualModel,
                Duration.ofSeconds(60));
    }
}
