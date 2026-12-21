package com.jn.harness.app.console.dto;

/** 自定义大模型测试连接结果：失败信息已脱敏，绝不包含明文 API Key。 */
public record ModelConfigTestResultDto(
        String configId,
        boolean ok,
        long durationMs,
        String actualModel,
        String backendId,
        String message,
        String errorCode) {
}
