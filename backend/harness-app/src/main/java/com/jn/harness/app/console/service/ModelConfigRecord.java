package com.jn.harness.app.console.service;

import java.time.Instant;

/** 用户自定义大模型配置持久化记录：apiKey 明文仅保存在本机 JSON 文件，不进入日志与审计。 */
public record ModelConfigRecord(
        String configId,
        String tenantId,
        String name,
        String provider,
        String baseUrl,
        String model,
        String apiKey,
        boolean enabled,
        Instant createdAt,
        Instant updatedAt) {
}
