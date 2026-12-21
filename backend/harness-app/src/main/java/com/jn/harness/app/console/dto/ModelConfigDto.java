package com.jn.harness.app.console.dto;

import com.jn.harness.app.console.service.ModelConfigRecord;

import java.time.Instant;

/** 用户自定义大模型配置视图：仅返回掩码 API Key，绝不回显明文。 */
public record ModelConfigDto(
        String configId,
        String name,
        String provider,
        String baseUrl,
        String model,
        String maskedApiKey,
        boolean hasApiKey,
        boolean enabled,
        String logicalModelId,
        Instant createdAt,
        Instant updatedAt) {

    public static final String CUSTOM_LOGICAL_MODEL_PREFIX = "custom:";

    public static ModelConfigDto from(ModelConfigRecord record) {
        if (record == null) {
            return null;
        }
        boolean hasKey = record.apiKey() != null && !record.apiKey().isBlank();
        return new ModelConfigDto(
                record.configId(),
                record.name(),
                record.provider(),
                record.baseUrl(),
                record.model(),
                hasKey ? maskApiKey(record.apiKey()) : "",
                hasKey,
                record.enabled(),
                logicalModelId(record.tenantId(), record.configId()),
                record.createdAt(),
                record.updatedAt());
    }

    /** 掩码 API Key：长度不小于 8 时保留前 4 位与后 4 位，否则返回 ****。 */
    public static String maskApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) {
            return "";
        }
        String value = apiKey.trim();
        if (value.length() >= 8) {
            return value.substring(0, 4) + "…" + value.substring(value.length() - 4);
        }
        return "****";
    }

    /** 自定义逻辑模型标识：custom:<tenantId>:<configId>。 */
    public static String logicalModelId(String tenantId, String configId) {
        return CUSTOM_LOGICAL_MODEL_PREFIX + tenantId + ":" + configId;
    }
}
