package com.jn.harness.app.console.dto;

import com.jn.harness.llm.auth.VirtualKey;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 虚拟 Key 列表条目：仅暴露掩码 Key 与允许的逻辑模型，绝不返回 apiKey 明文。 */
public record LlmKeyDto(
        String keyId,
        String tenantId,
        String maskedKey,
        List<String> allowedLogicalModels,
        boolean enabled,
        Instant createdAt) {

    public LlmKeyDto {
        allowedLogicalModels = allowedLogicalModels == null ? List.of() : List.copyOf(allowedLogicalModels);
    }

    public static LlmKeyDto from(VirtualKey key) {
        if (key == null) {
            return null;
        }
        return new LlmKeyDto(
                key.keyId(),
                key.tenantId(),
                maskKey(key.apiKey()),
                sortedModels(key.allowedLogicalModels()),
                key.enabled(),
                key.createdAt());
    }

    /** 掩码虚拟 Key：保留前 8 位与尾 4 位，中间以省略号替代。 */
    public static String maskKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return "";
        }
        String value = apiKey.trim();
        if (value.length() <= 12) {
            return "***";
        }
        return value.substring(0, 8) + "…" + value.substring(value.length() - 4);
    }

    static List<String> sortedModels(Set<String> models) {
        return models == null ? List.of() : models.stream().sorted().toList();
    }
}
