package com.jn.harness.llm.routing;

import com.jn.harness.common.error.ErrorCode;
import com.jn.harness.common.error.HarnessException;

/** 后端模型部署端点：提供方、OpenAI 兼容地址、真实模型名、密钥与每千 token 单价。 */
public record BackendEndpoint(
        String backendId,
        ModelProvider provider,
        String baseUrl,
        String actualModel,
        String apiKey,
        double inputPricePer1k,
        double outputPricePer1k) {

    public BackendEndpoint {
        if (backendId == null || backendId.isBlank()) {
            throw new HarnessException(ErrorCode.VALIDATION_ERROR, "后端标识不能为空");
        }
        provider = provider == null ? ModelProvider.LOCAL_STUB : provider;
        baseUrl = baseUrl == null || baseUrl.isBlank() ? provider.defaultBaseUrl() : baseUrl.trim();
        actualModel = actualModel == null || actualModel.isBlank() ? backendId : actualModel.trim();
        apiKey = apiKey == null ? "" : apiKey;
        inputPricePer1k = Math.max(0d, inputPricePer1k);
        outputPricePer1k = Math.max(0d, outputPricePer1k);
    }

    public static BackendEndpoint deepseek(String backendId, String actualModel, String apiKey) {
        return new BackendEndpoint(backendId, ModelProvider.DEEPSEEK, null, actualModel, apiKey, 0.002, 0.008);
    }

    public static BackendEndpoint qwen(String backendId, String actualModel, String apiKey) {
        return new BackendEndpoint(backendId, ModelProvider.QWEN, null, actualModel, apiKey, 0.004, 0.012);
    }

    public static BackendEndpoint sglang(String backendId, String actualModel, String baseUrl) {
        return new BackendEndpoint(backendId, ModelProvider.SGLANG_TRITON, baseUrl, actualModel, "", 0.0005, 0.0015);
    }

    public static BackendEndpoint stub(String backendId, String actualModel) {
        return new BackendEndpoint(backendId, ModelProvider.LOCAL_STUB, ModelProvider.LOCAL_STUB.defaultBaseUrl(),
                actualModel, "", 0.001, 0.002);
    }
}
