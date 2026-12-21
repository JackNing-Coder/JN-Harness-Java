package com.jn.harness.app.console.dto;

/** 用户自定义大模型配置创建/编辑请求：编辑时 apiKey 留空表示保留原值。 */
public record ModelConfigRequest(
        String name,
        String provider,
        String baseUrl,
        String model,
        String apiKey,
        Boolean enabled) {
}
