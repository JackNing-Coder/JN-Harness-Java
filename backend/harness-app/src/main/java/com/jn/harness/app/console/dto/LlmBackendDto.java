package com.jn.harness.app.console.dto;

import com.jn.harness.llm.routing.BackendEndpoint;

/** 后端模型端点：apiKey 仅以掩码字段 maskedApiKey 返回，绝不序列化原始密钥。 */
public record LlmBackendDto(
        String backendId,
        String provider,
        String baseUrl,
        String actualModel,
        String maskedApiKey,
        double inputPricePer1k,
        double outputPricePer1k) {

    public static LlmBackendDto from(BackendEndpoint endpoint) {
        if (endpoint == null) {
            return null;
        }
        return new LlmBackendDto(
                endpoint.backendId(),
                endpoint.provider() == null ? null : endpoint.provider().name(),
                endpoint.baseUrl(),
                endpoint.actualModel(),
                LlmKeyDto.maskKey(endpoint.apiKey()),
                endpoint.inputPricePer1k(),
                endpoint.outputPricePer1k());
    }
}
