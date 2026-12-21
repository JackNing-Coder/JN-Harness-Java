package com.jn.harness.app.console.dto;

import com.jn.harness.llm.auth.VirtualKey;

import java.time.Instant;
import java.util.List;

/** 虚拟 Key 签发响应：apiKey 明文仅在本次响应出现一次，其余场景一律返回掩码。 */
public record LlmIssuedKeyDto(
        String keyId,
        String tenantId,
        String apiKey,
        String maskedKey,
        List<String> allowedLogicalModels,
        boolean enabled,
        Instant createdAt,
        String notice) {

    /** 签发响应中的一次性明文提示。 */
    public static final String PLAINTEXT_NOTICE = "请立即保存该明文 apiKey，后续列表与查询仅返回掩码";

    public LlmIssuedKeyDto {
        allowedLogicalModels = allowedLogicalModels == null ? List.of() : List.copyOf(allowedLogicalModels);
    }

    public static LlmIssuedKeyDto from(VirtualKey key) {
        if (key == null) {
            return null;
        }
        LlmKeyDto masked = LlmKeyDto.from(key);
        return new LlmIssuedKeyDto(
                masked.keyId(),
                masked.tenantId(),
                key.apiKey(),
                masked.maskedKey(),
                masked.allowedLogicalModels(),
                masked.enabled(),
                masked.createdAt(),
                PLAINTEXT_NOTICE);
    }
}
