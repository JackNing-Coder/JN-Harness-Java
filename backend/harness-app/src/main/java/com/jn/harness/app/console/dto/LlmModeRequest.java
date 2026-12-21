package com.jn.harness.app.console.dto;

/** 平台默认调用模式更新请求：mode 必填，openai-compatible 时必须提供 platformModelConfigId。 */
public record LlmModeRequest(
        String mode,
        String platformModelConfigId) {
}
